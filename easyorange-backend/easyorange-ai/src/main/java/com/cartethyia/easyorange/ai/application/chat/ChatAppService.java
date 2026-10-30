package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.support.AiMdcContext;
import com.cartethyia.easyorange.ai.application.support.ModelCaller;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.AiResultCode;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.exception.TokenBudgetExceededException;
import com.cartethyia.easyorange.ai.domain.model.ChatSource;
import com.cartethyia.easyorange.ai.domain.model.ChatTurn;
import com.cartethyia.easyorange.ai.domain.model.UserPreference;
import com.cartethyia.easyorange.ai.domain.port.ChatSessionPort;
import com.cartethyia.easyorange.ai.domain.port.ChatStreamHandler;
import com.cartethyia.easyorange.ai.domain.port.PromptRegistryPort;
import com.cartethyia.easyorange.ai.domain.port.UserPreferenceRepository;
import com.cartethyia.easyorange.common.exception.BaseBusinessException;
import com.cartethyia.easyorange.common.exception.BusinessException;
import com.cartethyia.easyorange.framework.lock.DistributedLockPort;
import com.cartethyia.easyorange.framework.lock.LockAcquisitionException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * AI 智能对话（工具循环编排）— 多轮记忆 + 多步工具循环 + 引用溯源 + 语义缓存 + 预算治理；与搜索页的结构化检索正交：那边「一次查询定结果」，这里模型自己决定检索几轮、查什么。
 * <p>
 * 链路：记忆装配（Redis 会话窗口 + 用户偏好表，过 {@link ChatContextTrimmer} 裁 token）→ 工具循环（{@link ChatToolLoop}，
 * 轮数 / 预算超限用已积累观察直接生成、决策失败补检索一次）→ 生成回答（{@link ChatPromptAssembler}，末尾 [来源:标题] 溯源）；
 * 流式预算前置检查手动做，理由见 {@link ChatBudgetGuard}。
 * <p>
 * 流式与非流式共用 {@link #runTurn} 一条生命周期（缓存探查 → 预算预留 → 会话锁 → 生成 → 写回），差异只在结局的交付方式：
 * 非流式映射成返回值 / 异常，流式映射成 SSE 事件。两套出口各写一遍会让「缓存命中、预算超限、锁冲突、故障兜底」四类结局
 * 逐条分叉，改一处漏一处。
 */
@Slf4j
@Service
public class ChatAppService {

    private static final String CHAT_PROMPT = "ai_chat_system";

    private static final String DEGRADED_METRIC = "easyorange.ai.chat.degraded";
    private static final String SESSION_BUSY_METRIC = "easyorange.ai.chat.session.busy";
    private static final String STREAM_ABORTED_METRIC = "easyorange.ai.chat.stream.aborted";
    /** 一次成功问答的端到端耗时（循环 + 生成 + 落盘）— 对外引用的延迟数字只有这一处指标源；缓存命中、空问题与失败轮不进分布，否则 p95 与真实生成延迟不可比。 */
    private static final String TURN_DURATION_METRIC = "easyorange.ai.chat.turn.duration";

    private static final String EMPTY_QUESTION_TEXT = "请描述你的问题";

    private static final String SESSION_BUSY_TEXT = "上一条消息还在处理中，请稍候再试";

    private static final String BUDGET_EXHAUSTED_TEXT = "今日 AI 调用预算已用尽，请明天再试";

    /** 会话串行锁键前缀 —— 锁粒度 = 会话，后到请求排队到前一轮完整落盘之后。 */
    private static final String SESSION_LOCK_PREFIX = "eo:chat:session-lock:";

    /** 引用来源下发条数上限 — product_detail 的观察物不单列：它查的就是 product_search 已召回的商品，重复下发挤掉新召回。 */
    private static final int SOURCE_LIMIT = 3;

    private static final int CACHE_REPLAY_CHUNK_CHARS = 8;

    private final ChatModel chatModel;
    private final PromptRegistryPort promptRegistry;
    private final ModelCaller modelCaller;
    private final ChatAnswerCache answerCache;
    private final ChatSessionPort sessionStore;
    private final UserPreferenceRepository preferenceRepository;
    private final ChatToolLoop toolCallLoop;
    private final ChatBudgetGuard budgetGuard;
    private final ChatContextTrimmer contextTrimmer;
    private final DistributedLockPort distributedLockPort;
    private final AiProperties aiProperties;

    /**
     * 降级计数按原因各一字段 —— {@code reason} tag 值是时序契约（改字段名不改 tag），构造期注册、热路径零查找。
     * STALE = 供应商故障复用旧回答兜底，UNAVAILABLE = 无旧回答、返回统一降级文案。
     */
    private final Counter staleDegradedCounter;

    private final Counter unavailableDegradedCounter;

    private final Counter sessionBusyCounter;

    private final Counter streamAbortedCounter;

    private final Timer turnTimer;

    public ChatAppService(
            ChatModel chatModel,
            PromptRegistryPort promptRegistry,
            ModelCaller modelCaller,
            ChatAnswerCache answerCache,
            ChatSessionPort sessionStore,
            UserPreferenceRepository preferenceRepository,
            ChatToolLoop toolCallLoop,
            ChatBudgetGuard budgetGuard,
            ChatContextTrimmer contextTrimmer,
            DistributedLockPort distributedLockPort,
            AiProperties aiProperties,
            MeterRegistry meterRegistry) {
        this.chatModel = chatModel;
        this.promptRegistry = promptRegistry;
        this.modelCaller = modelCaller;
        this.answerCache = answerCache;
        this.sessionStore = sessionStore;
        this.preferenceRepository = preferenceRepository;
        this.toolCallLoop = toolCallLoop;
        this.budgetGuard = budgetGuard;
        this.contextTrimmer = contextTrimmer;
        this.distributedLockPort = distributedLockPort;
        this.aiProperties = aiProperties;
        this.staleDegradedCounter = meterRegistry.counter(DEGRADED_METRIC, "reason", "stale");
        this.unavailableDegradedCounter = meterRegistry.counter(DEGRADED_METRIC, "reason", "unavailable");
        this.sessionBusyCounter = meterRegistry.counter(SESSION_BUSY_METRIC);
        this.streamAbortedCounter = meterRegistry.counter(STREAM_ABORTED_METRIC);
        this.turnTimer = Timer.builder(TURN_DURATION_METRIC)
                .description("一次成功问答的端到端耗时（循环 + 生成 + 落盘，不含缓存命中、锁等待与失败轮）")
                .publishPercentileHistogram()
                .register(meterRegistry);
    }

    /**
     * 非流式回答 — 供应商故障不抛异常：有 stale 旧回答就复用、没有就返回降级文案，都置 degraded 并计入降级指标；上抛只会
     * 变成 500 + 通用错误码，也与流式路径的 error 事件口径不一致。预算超限等业务异常照旧上抛（4xx，不伪装成降级）。
     * 语义缓存在 {@code forceFresh} 下读写都跳过，stale 缓存随每次成功回答无条件刷新 —— forceFresh 只绕语义缓存，故障时
     * 仍拿得到旧回答。身份由入站适配层显式传入（见 {@link #streamAnswer}）。
     */
    public ChatAnswer answer(ChatRequest request, String userId) {
        return answer(request, userId, null);
    }

    /**
     * RAG 有效性对照的「无检索来源」臂 — {@code allowedTools} 只挂 finish：模型拿不到任何检索工具的 schema，只能凭自身
     * 知识作答。装配点与生产路径同一条（同一方法、同一 prompt、同一 Judge），唯一变量是工具面，两臂差分可归因到检索来源本身。
     */
    public ChatAnswer answer(ChatRequest request, String userId, @Nullable Set<String> allowedTools) {
        if (!StringUtils.hasText(request.question())) {
            return new ChatAnswer(EMPTY_QUESTION_TEXT, List.of(), request.sessionId(), false);
        }
        // 归属进 MDC：调用日志 / 工具 trace / Langfuse span 属性都从这一处读取，业务签名不被观测字段污染
        try (var ignored = AiMdcContext.open(userId, request.sessionId())) {
            return switch (runTurn(request, userId, null, allowedTools)) {
                case TurnResult.Generated generated -> generated.answer();
                case TurnResult.Replayed replayed -> replayed.answer();
                case TurnResult.BudgetExhausted ignoredBudget -> throw new TokenBudgetExceededException();
                case TurnResult.SessionBusy ignoredBusy ->
                    new ChatAnswer(SESSION_BUSY_TEXT, List.of(), request.sessionId(), false);
                case TurnResult.BusinessFailed failed -> throw failed.cause();
                case TurnResult.Unavailable ignoredUnavailable -> ChatAnswer.unavailable(request.sessionId());
            };
        }
    }

    /**
     * 流式回答（SSE）：step → outcome → token 逐段回调，错误统一走 {@link ChatStreamHandler#onError}。语义缓存与非流式同一模式：
     * 命中按固定块回放 token 并重放 sources 事件（不进循环、无 step 事件），也不碰会话记忆与会话锁 —— 没有需要串行化
     * 的共享状态。供应商故障的 stale 兜底也与非流式同口径 —— 有旧回答按固定块回放（标 degraded），无才 unavailable 文案。
     * <p>
     * 身份必须由调用方显式传入而非在这里读安全上下文：流式跑在 Controller 提交的另一线程上，{@code
     * SecurityContextHolder} 的 ThreadLocal 不会跟过去，读恒为空 —— 长期偏好不加载、偏好写不进库；
     * 传进来的 userId 随后经 {@link AiMdcContext} 进 MDC，Langfuse span 与调用日志才有归属。
     * 流末帧用量由 {@link ModelCaller} 记账（本入口只做预留，真实记账按供应商回报）。
     */
    public void streamAnswer(ChatRequest request, String userId, ChatStreamHandler handler) {
        if (!StringUtils.hasText(request.question())) {
            handler.onError(EMPTY_QUESTION_TEXT);
            return;
        }
        try (var ignored = AiMdcContext.open(userId, request.sessionId())) {
            try {
                switch (runTurn(request, userId, handler, null)) {
                    case TurnResult.Generated generated ->
                        handler.onDone(generated.answer().answer());
                    case TurnResult.Replayed replayed -> replayCached(replayed.answer(), handler);
                    case TurnResult.BudgetExhausted ignoredBudget -> {
                        log.warn("action=token_budget_exceeded, scenario={}", ModelCallScope.CHAT.budgetScenario());
                        handler.onError(BUDGET_EXHAUSTED_TEXT);
                    }
                    case TurnResult.SessionBusy ignoredBusy -> handler.onError(SESSION_BUSY_TEXT);
                    case TurnResult.BusinessFailed failed -> {
                        // 业务异常（空回答等）不进 stale 兜底 —— 与非流式「业务异常照旧上抛、不伪装成降级」同一分野；
                        // 流式没有异常通道，用户仍会拿到降级文案，所以照实计入 unavailable
                        recordUnavailableDegradation(request.question(), failed.cause());
                        handler.onError(ChatAnswer.UNAVAILABLE_TEXT);
                    }
                    case TurnResult.Unavailable ignoredUnavailable -> handler.onError(ChatAnswer.UNAVAILABLE_TEXT);
                }
            } catch (ChatStreamAbortedException e) {
                // 客户端中途离开（刷新 / 关页）是正常中断而非模型故障：不打 ERROR、不计入 chat.degraded（否则每次刷新都虚高降级率）、不回 onError（事件已无听众）
                log.debug("action=chat_stream_aborted, question={}", request.question());
                streamAbortedCounter.increment();
            }
        }
    }

    /**
     * 一次问答的完整生命周期 — 两条出口共用，差异只在结局怎么交付。
     * <p>
     * 顺序即口径：缓存探查在预算预留之前（命中不产生生成费用，不该被预算闸门挡住）；预留在会话锁之前（锁等待期间也占住
     * 本次调用的额度）；stale 兜底只对非业务异常生效（业务异常是「模型给了不可用结果」，复用旧回答会掩盖问题）。
     */
    private TurnResult runTurn(
            ChatRequest request,
            String userId,
            @Nullable ChatStreamHandler handler,
            @Nullable Set<String> allowedTools) {
        long deadlineNanos = loopDeadlineNanos();
        try {
            ChatAnswerCache.Probe probe = answerCache.probe(request, userId);
            if (probe.hit() != null) {
                return new TurnResult.Replayed(probe.hit().withSessionId(request.sessionId()));
            }
            var reservation = budgetGuard.tryReserve(userId);
            if (reservation == null) {
                return new TurnResult.BudgetExhausted();
            }
            try {
                ChatAnswer answer = answerWithSessionLock(request, userId, handler, allowedTools, deadlineNanos);
                answerCache.store(request, userId, probe, answer);
                return new TurnResult.Generated(answer);
            } finally {
                reservation.release();
            }
        } catch (ChatStreamAbortedException e) {
            // 客户端离开不是模型故障：原样交给流式入口静默收尾，不能被下面的兜底吞成「降级回答」
            throw e;
        } catch (LockAcquisitionException e) {
            recordSessionBusy(request.sessionId());
            return new TurnResult.SessionBusy();
        } catch (BaseBusinessException e) {
            return new TurnResult.BusinessFailed(e);
        } catch (Exception e) {
            ChatAnswer stale = answerCache.stale(userId, request.question());
            if (stale != null) {
                log.warn(
                        "action=chat_degraded, reason=stale, question={}, cause={}",
                        request.question(),
                        e.getMessage());
                staleDegradedCounter.increment();
                return new TurnResult.Replayed(stale.asDegraded().withSessionId(request.sessionId()));
            }
            recordUnavailableDegradation(request.question(), e);
            return new TurnResult.Unavailable();
        }
    }

    /** 一次问答的结局 — 两条出口各自把它映射成返回值 / 异常 / SSE 事件；sealed 让新增出口时编译器点名所有待改处。 */
    private sealed interface TurnResult {

        /** 实时生成完成：token / sources 已在生成过程中推送，只差收尾。 */
        record Generated(ChatAnswer answer) implements TurnResult {}

        /** 缓存命中或 stale 兜底：内容已定稿，需要按块回放（degraded 标记随回答带回）。 */
        record Replayed(ChatAnswer answer) implements TurnResult {}

        record BudgetExhausted() implements TurnResult {}

        record SessionBusy() implements TurnResult {}

        /** 业务异常（空回答等）：非流式照旧上抛 4xx，流式转降级文案。 */
        record BusinessFailed(BaseBusinessException cause) implements TurnResult {}

        /** 非业务故障且无旧回答可复用：已计入 degraded/unavailable，调用方只需交付统一文案。 */
        record Unavailable() implements TurnResult {}
    }

    /** 缓存命中回放 — sources 先行（与实时生成的事件顺序一致），按固定块推 token；不补人为延迟，缓存命中的价值就是快。 */
    private void replayCached(ChatAnswer cached, ChatStreamHandler handler) {
        if (cached.degraded()) {
            // 流式没有返回值通道，degraded 只能走事件；非流式由 ChatAnswer.degraded 带回
            handler.onDegraded();
        }
        if (!cached.sources().isEmpty()) {
            handler.onSources(cached.sources());
        }
        String answer = cached.answer();
        for (int i = 0; i < answer.length(); i += CACHE_REPLAY_CHUNK_CHARS) {
            handler.onToken(answer.substring(i, Math.min(i + CACHE_REPLAY_CHUNK_CHARS, answer.length())));
        }
        handler.onDone(answer);
    }

    private void recordSessionBusy(String sessionId) {
        log.warn("action=chat_session_busy, sessionId={}", sessionId);
        sessionBusyCounter.increment();
    }

    private void recordUnavailableDegradation(String question, Exception cause) {
        log.error("action=chat_degraded, reason=unavailable, question={}", question, cause);
        unavailableDegradedCounter.increment();
    }

    /**
     * 工具循环的墙钟截止 — 从请求进入起算，先扣掉一次收尾生成的槽位超时：循环跑满后降级动作本身还要有整次生成的
     * 时间，否则「先降级再生成」依旧会撞上流预算。锁等待与缓存探查都吃这同一份预算。
     */
    private long loopDeadlineNanos() {
        long loopBudgetMs =
                aiProperties.stream().timeoutMs() - aiProperties.text().timeout();
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(loopBudgetMs);
    }

    private ChatAnswer answerWithSessionLock(
            ChatRequest request,
            String userId,
            @Nullable ChatStreamHandler handler,
            @Nullable Set<String> allowedTools,
            long deadlineNanos) {
        String sessionId = request.sessionId();
        if (!StringUtils.hasText(sessionId)) {
            // 无会话即无共享状态，没有需要串行化的 load→save，直接执行
            return generateWithToolLoop(request, userId, handler, allowedTools, deadlineNanos);
        }
        // 同会话串行：load→loop→save 非原子，并发请求会互相串写历史（读到半轮、写丢轮）；per-session
        // 锁把后到请求排队到前一轮完整落盘之后，等待超时按业务提示返回不伪装成降级；无事务上下文，锁在方法返回即释放
        return distributedLockPort.executeWithLocks(
                List.of(SESSION_LOCK_PREFIX + userId + ":" + sessionId),
                aiProperties.chat().sessionLockWaitSeconds(),
                () -> generateWithToolLoop(request, userId, handler, allowedTools, deadlineNanos));
    }

    private ChatAnswer generateWithToolLoop(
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
            turnTimer.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            return new ChatAnswer(answer, sources, request.sessionId(), false);
        } catch (ChatStreamAbortedException e) {
            // 中断轮照落历史：预算已花、半截回答用户已看到，不落盘则刷新后追问「继续」丢上下文；
            // 空 partial（循环阶段就中断）与空 sessionId（无会话）都无需落盘，saveTurns 对空参幂等跳过。
            // 原样上抛，由 streamAnswer 按中断静默收尾（不打错误、不进降级率）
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
