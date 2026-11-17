package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.llm.ModelCaller;
import com.cartethyia.easyorange.ai.application.toolcall.ChatStreamHandler;
import com.cartethyia.easyorange.ai.domain.enums.AiResultCode;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.model.ChatSource;
import com.cartethyia.easyorange.ai.domain.model.ChatTurn;
import com.cartethyia.easyorange.ai.domain.model.UserPreference;
import com.cartethyia.easyorange.ai.domain.port.ChatSessionPort;
import com.cartethyia.easyorange.ai.domain.port.PromptRegistryPort;
import com.cartethyia.easyorange.ai.domain.repository.UserPreferenceRepository;
import com.cartethyia.easyorange.common.exception.BusinessException;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Component;

/**
 * 一次问答的生成阶段 — 装配记忆（Redis 会话窗口 + 用户偏好，经 {@link ChatContextTrimmer} 裁 token）→ 工具循环
 * （{@link ChatToolLoop}，模型自己决定查几轮，轮数或预算用完就拿已查到的结果直接作答）→ 装配 prompt
 * （{@link ChatPromptAssembler}，末尾附 [来源:标题] 溯源）→ 模型调用 → 记忆落盘。
 * <p>
 * 与搜索页「一次查询定结果」互补：那边结构化检索，这边模型自主决策。缓存写入与会话锁不在这里 —— 两者都是
 * 入口的治理决策：缓存命中不产生生成费用，锁要覆盖 load→loop→save 整段。
 */
@Component
@RequiredArgsConstructor
public class ChatTurnGenerator {

    private static final String CHAT_PROMPT = "ai_chat_system";

    /** 引用来源下发条数上限 — product_detail 的观察物不单列：它查的就是 product_search 已召回的商品，重复下发挤掉新召回。 */
    private static final int SOURCE_LIMIT = 3;

    private final ChatModel chatModel;
    private final PromptRegistryPort promptRegistry;
    private final ModelCaller modelCaller;
    private final ChatSessionPort sessionStore;
    private final UserPreferenceRepository preferenceRepository;
    private final ChatToolLoop toolCallLoop;
    private final ChatContextTrimmer contextTrimmer;
    private final ChatMetrics metrics;

    /**
     * 生成一轮回答并落盘 — 调用方已通过缓存探查、预算预留与会话锁，这里只管把这一轮答出来。
     * <p>
     * {@code deadlineNanos} 是循环墙钟截止（绝对 {@code System.nanoTime}），由入口从请求进入起算并扣掉收尾生成的
     * 槽位超时；{@code handler} / {@code allowedTools} 可空（非流式、以及评估跑批的全量工具面）。
     */
    ChatAnswer generate(
            ChatRequest request,
            String userId,
            @Nullable ChatStreamHandler handler,
            @Nullable Set<String> allowedTools,
            long deadlineNanos) {
        long start = System.nanoTime();
        try {
            // token 级上下文治理：轮数窗口（存储侧）之上再按 token 预算裁注入窗口，一处裁、决策与生成两处生效
            List<ChatTurn> history = contextTrimmer.trim(sessionStore.loadRecent(userId, request.sessionId()));
            // 机器主体在写侧被 ChatTools 拒收偏好，此处查到的恒为空表，无需特判
            List<UserPreference> prefs = preferenceRepository.findByUserId(userId);

            ChatToolLoop.Result loopResult = toolCallLoop.run(new ChatToolLoop.Input(
                    request.question(),
                    request.sessionId(),
                    userId,
                    history,
                    prefs,
                    handler,
                    allowedTools,
                    deadlineNanos));

            List<ChatSource> sources =
                    ChatSource.merge(loopResult.knowledgeHits(), loopResult.productHits(), SOURCE_LIMIT);
            if (handler != null && !sources.isEmpty()) {
                handler.onSources(sources);
            }

            List<Message> messages = ChatPromptAssembler.assemble(
                    promptRegistry.require(CHAT_PROMPT), request.question(), history, prefs, loopResult);
            String answer = handler != null
                    ? modelCaller.callTextStream(chatModel, ModelCallScope.CHAT, messages, handler::onToken)
                    : modelCaller.callText(chatModel, ModelCallScope.CHAT, messages);
            if (answer == null || answer.isBlank()) {
                // 空回答 = 模型没给可用结果：抛显式业务码而非裸 IllegalStateException（后者落 500）
                throw BusinessException.of(AiResultCode.AI_UNAVAILABLE, "模型返回空回答");
            }

            // 一轮对话一次写入（提问 + 回答），存储侧一次落盘也不会留下半轮记忆
            sessionStore.saveTurns(
                    userId,
                    request.sessionId(),
                    List.of(ChatTurn.user(request.question()), ChatTurn.assistant(answer)));
            // 只圈跑通生成的请求：失败轮（含超时 / 断流）不进 p95，否则分布被故障样本拖偏
            metrics.turn(System.nanoTime() - start);
            return new ChatAnswer(answer, sources, request.sessionId(), false);
        } catch (ChatStreamAbortedException e) {
            // 中断轮照落历史：预算已花、半截回答用户已看到，不落盘则刷新后追问「继续」丢上下文；
            // 空 partial（循环阶段就中断）与空 sessionId（无会话）都无需落盘，saveTurns 对空参幂等跳过。
            // 原样上抛，由入口按中断静默收尾（不打错误、不进降级率）
            String partial = e.partialText();
            if (partial != null && !partial.isBlank()) {
                sessionStore.saveTurns(
                        userId,
                        request.sessionId(),
                        List.of(ChatTurn.user(request.question()), ChatTurn.assistant(partial)));
            }
            throw e;
        }
    }
}
