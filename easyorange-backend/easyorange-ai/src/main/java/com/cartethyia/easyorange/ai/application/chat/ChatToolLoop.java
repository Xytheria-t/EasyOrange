package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.application.support.FailureMessages;
import com.cartethyia.easyorange.ai.application.support.UntrustedTextSanitizer;
import com.cartethyia.easyorange.ai.application.toolcall.ChatStreamHandler;
import com.cartethyia.easyorange.ai.application.toolcall.ParsedToolCall;
import com.cartethyia.easyorange.ai.application.toolcall.RoundPlanner;
import com.cartethyia.easyorange.ai.application.toolcall.ToolCallArguments;
import com.cartethyia.easyorange.ai.application.toolcall.ToolCallDecider;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopKernel;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopOutcome;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.model.ChatTurn;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.ProductDetail;
import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import com.cartethyia.easyorange.ai.domain.model.UserPreference;
import com.cartethyia.easyorange.ai.domain.port.PromptRegistryPort;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

/**
 * 买家「找货对话」的多步工具循环（ReAct 编排器）—— 一次提问进来，逐轮「决策 → 执行工具 → 回填观察」，直到模型认为信息已够。
 * <p>
 * 调用位置：上游 {@code ChatAppService} 装配好问题、历史、偏好与工具白名单传进来；循环机制（for 循环、四条出口、
 * 协议回填）在 {@link ToolLoopKernel}，与卖家发布流程共用。本类只提供买家这条流程的配置：system prompt、首轮上下文、
 * 工具集、轮数上限、预算判定与降级动作；不写循环、不调模型、不查库。
 * <p>
 * 降级动作 = 已积累观察不丢弃：轮数 / 预算超限 → 用已积累观察直接生成；决策失败 → 补一次检索（白名单未含检索的消融臂
 * 跳过 —— 补检索会把该臂的检索来源加回来）。
 */
@Slf4j
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class ChatToolLoop {

    /**
     * 机器主体标识 —— 唯一非登录调用方是评估跑批：会话 / 缓存键照常按此主体隔离；经 {@link #attributedUserId}
     * 统一映射成 null 后偏好写不进（{@link ChatTools} 拒收）、trace 的 user_id 为空。
     */
    public static final String MACHINE_SUBJECT = "machine";

    /** 决策对话的 system prompt 键（与 {@code prompts/ai_chat_tool.yml} 的 name 同名）。 */
    private static final String CHAT_TOOL_PROMPT = "ai_chat_tool_system";

    private final PromptRegistryPort promptRegistry;
    private final ChatToolsFactory toolsFactory;
    private final ToolCallDecider decider;
    private final ToolLoopKernel loopKernel;
    private final ChatTokenBudget budgetGuard;
    private final AiProperties aiProperties;
    private final ChatLoopMetrics metrics;

    /**
     * 一次循环的输入 — 记忆（历史 / 偏好）由调用方装配，循环只管「决策 → 工具 → 观察」。
     *
     * @param sessionId 可空（请求不带会话），两处消费方各自兜底：trace 的 session_id 补 {@code anonymous} 哨兵、会话记忆 fail-open
     * @param userId 评估跑批传 {@link #MACHINE_SUBJECT}，偏好不落库
     * @param streamHandler 可空：非流式路径不推 step 事件，trace / 指标照常
     * @param allowedTools 工具白名单，判定语义见 {@link #allows}；RAG 有效性对照的「无检索来源」臂据此只挂
     *                     {@link ChatTools#TOOL_FINISH}（消融变量只落在工具装配上）
     * @param deadlineNanos 循环墙钟截止（绝对 {@code System.nanoTime}）— 由调用方从请求进入起算、扣掉收尾生成
     *                     的槽位超时；{@code Long.MAX_VALUE} = 不限（评估跑批）
     */
    public record Input(
            String question,
            @Nullable String sessionId,
            String userId,
            List<ChatTurn> history,
            List<UserPreference> prefs,
            @Nullable ChatStreamHandler streamHandler,
            @Nullable Set<String> allowedTools,
            long deadlineNanos) {

        public Input(
                String question,
                @Nullable String sessionId,
                String userId,
                List<ChatTurn> history,
                List<UserPreference> prefs,
                @Nullable ChatStreamHandler streamHandler) {
            this(question, sessionId, userId, history, prefs, streamHandler, null, Long.MAX_VALUE);
        }

        public Input(
                String question,
                @Nullable String sessionId,
                String userId,
                List<ChatTurn> history,
                List<UserPreference> prefs,
                @Nullable ChatStreamHandler streamHandler,
                @Nullable Set<String> allowedTools) {
            this(question, sessionId, userId, history, prefs, streamHandler, allowedTools, Long.MAX_VALUE);
        }

        /** 白名单判定（装配过滤与降级补检索共用）：null = 不限（生产路径即全量工具集），非空只放行名单内工具。 */
        public boolean allows(String toolName) {
            return allowedTools == null || allowedTools.contains(toolName);
        }
    }

    /**
     * 循环结果 — 召回物供生成装配与溯源，outcome / rounds 供指标与降级归因，toolPath 供路由准确率评估（对照金标准集
     * {@code expected_tools}）：rounds 含 finish 轮、不计决策失败轮，降级补检索不进 toolPath。
     */
    public record Result(
            List<KnowledgeHit> knowledgeHits,
            List<ProductHit> productHits,
            List<ProductDetail> details,
            ToolLoopOutcome outcome,
            int rounds,
            List<String> toolPath) {

        /** 出循环时一次性定稿 — 三个召回物来自 {@code tools} 实例上已积累的累加器，循环只有这一处读它。 */
        static Result of(ChatTools tools, ToolLoopOutcome outcome, int rounds, List<String> toolPath) {
            return new Result(
                    tools.knowledgeHits(),
                    tools.productHits(),
                    tools.details(),
                    outcome,
                    rounds,
                    List.copyOf(toolPath));
        }
    }

    // ── 入口与装配 ──

    /** 入口：跑完一次完整的多步循环，返回召回物（知识 / 商品 / 详情）与出口、轮数、工具轨迹。 */
    public Result run(Input input) {
        ChatTools tools = toolsFactory.create(attributedUserId(input));
        ToolLoopKernel.Result result = loopKernel.run(spec(input, tools));
        return Result.of(tools, result.outcome(), result.rounds(), result.toolPath());
    }

    /** 组装内核所需的规格 —— 十二项经 builder 按名装配，与 {@link ToolLoopKernel.Spec} 的字段一一对应。 */
    private ToolLoopKernel.Spec spec(Input input, ChatTools tools) {
        return ToolLoopKernel.Spec.builder()
                .systemPrompt(promptRegistry.require(CHAT_TOOL_PROMPT))
                .firstUserMessage(firstUserMessage(input))
                .toolCallbacks(toolCallbacks(tools, input))
                .maxRounds(aiProperties.toolLoop().maxRounds())
                .roundDecider(roundDecider())
                .budgetExhausted(() -> budgetGuard.exhausted(attributedUserId(input)))
                .deadlineExceeded(() -> deadlineExceeded(input.deadlineNanos()))
                .decisionFailedFallback(() -> fallbackSearch(input, tools))
                .sessionId(input.sessionId())
                .userId(attributedUserId(input))
                .streamHandler(input.streamHandler())
                .listener(metrics)
                .build();
    }

    /** {@code Long.MAX_VALUE} 是「不限」哨兵：nanoTime 可以取负，不能拿 0 当未设置。 */
    private static boolean deadlineExceeded(long deadlineNanos) {
        return deadlineNanos != Long.MAX_VALUE && System.nanoTime() > deadlineNanos;
    }

    @Nullable
    private static String attributedUserId(Input input) {
        return MACHINE_SUBJECT.equals(input.userId()) ? null : input.userId();
    }

    /** 白名单在装配层生效 —— 模型拿不到工具 schema 就调不到。 */
    private static List<ToolCallback> toolCallbacks(ChatTools tools, Input input) {
        return Arrays.stream(ToolCallbacks.from(tools))
                .filter(callback -> input.allows(callback.getToolDefinition().name()))
                .toList();
    }

    // ── 首轮上下文 ──

    /**
     * 首条 user 消息（历史 / 偏好 / 问题）— 每请求固定、全部轮次共享：改一个字节这轮的 KV cache 就作废。块序按
     * 「已写字节不再重写」排：历史追加式增长（跨轮前缀逐字节复用）→ 偏好少变 → 问题每轮必变，殿后兼取「数据在前、
     * 任务在后」。三个分量剥掉标签形态后统一进块（与生成侧同形）—— 这条上下文决定调哪个工具，散文小标题能被块内
     * 用户文本仿写，剥掉后仿不出来。
     */
    private static String firstUserMessage(Input input) {
        String history = UntrustedTextSanitizer.stripTags(formatHistory(input.history()));
        String preferences = UntrustedTextSanitizer.stripTags(UserPreference.format(input.prefs()));
        String question = UntrustedTextSanitizer.stripTags(input.question());
        return """
                <history>
                %s
                </history>

                <user_preferences>
                %s
                </user_preferences>

                <user_question>
                %s
                </user_question>
                """.formatted(history, preferences, question);
    }

    private static String formatHistory(List<ChatTurn> history) {
        if (history.isEmpty()) {
            return "(无)";
        }
        return history.stream()
                .map(turn -> (turn.role().isUser() ? "用户" : "助手") + ": " + turn.content())
                .collect(Collectors.joining("\n"));
    }

    // ── 决策 ──

    /** 决策恒用快模型（路由角色 decision），记账进 chat 预算；入参摘要按本流程的工具集取。 */
    private RoundPlanner roundDecider() {
        return (sessionId, messages, callbacks) ->
                decider.nextSteps(sessionId, messages, callbacks, ModelCallScope.CHAT, ChatToolLoop::toolInputOf);
    }

    /** 工具入参摘要（trace 落库与失败日志用）— 工具名缺失已在 {@link ParsedToolCall} 构造期统一成空串，
     * 这里走 default 分支即可。 */
    private static String toolInputOf(ParsedToolCall decision) {
        ToolCallArguments parsed = decision.parsedArguments();
        return switch (decision.tool()) {
            case ChatTools.TOOL_PRODUCT_DETAIL -> parsed.productId();
            case ChatTools.TOOL_COMPARE_PRODUCTS ->
                parsed.productIds() == null ? null : String.join("、", parsed.productIds());
            case ChatTools.TOOL_REMEMBER_PREFERENCE ->
                orEmpty(parsed.preferenceKey()) + "=" + orEmpty(parsed.preferenceValue());
            default -> parsed.query();
        };
    }

    private static String orEmpty(@Nullable String value) {
        return value == null ? "" : value;
    }

    // ── 降级 ──

    /** 决策失败的降级补检索 — 判重规则与工具步一致（在 {@code ChatTools} 内），自身故障不外抛（对话不死在降级路径）。 */
    private void fallbackSearch(Input input, ChatTools tools) {
        if (!input.allows(ChatTools.TOOL_KNOWLEDGE_SEARCH)) {
            return;
        }
        try {
            tools.searchKnowledgeForFallback(input.question());
        } catch (Exception e) {
            log.warn(
                    "action=tool_call_fallback_search_failed, sessionId={}, reason={}",
                    input.sessionId(),
                    FailureMessages.of(e));
        }
    }
}
