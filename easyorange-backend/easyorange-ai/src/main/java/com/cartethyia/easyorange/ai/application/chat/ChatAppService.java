package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.llm.ModelCaller;
import com.cartethyia.easyorange.ai.application.support.AiMdcContext;
import com.cartethyia.easyorange.ai.application.toolcall.ChatStreamHandler;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.exception.TokenBudgetExceededException;
import com.cartethyia.easyorange.common.exception.BaseBusinessException;
import com.cartethyia.easyorange.framework.lock.DistributedLockPort;
import com.cartethyia.easyorange.framework.lock.LockAcquisitionException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * AI 智能对话的用例入口 —— 治理决策与交付都在本类：语义缓存探查 / 日预算预留与释放 / 同会话串行锁 / 四类结局的
 * 归因与呈现；生成细节（历史裁剪 → 工具循环 → prompt → 模型 → 落盘）在 {@link ChatTurnGenerator}。
 * <p>
 * 流式与非流式共用 {@link #runTurn} 一条生命周期（缓存探查 → 预算预留 → 会话锁 → 生成 → 写回），差异只在结局的
 * 交付方式（返回值 / 异常 vs SSE 事件）——两套各写一遍，四类结局会逐条分叉、改一处漏一处。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatAppService {

    private static final String EMPTY_QUESTION_TEXT = "请描述你的问题";

    private static final String SESSION_BUSY_TEXT = "上一条消息还在处理中，请稍候再试";

    private static final String BUDGET_EXHAUSTED_TEXT = "今日 AI 调用预算已用尽，请明天再试";

    /** 会话串行锁键前缀 —— 锁粒度 = 会话，后到请求排队到前一轮完整落盘之后。 */
    private static final String SESSION_LOCK_PREFIX = "eo:chat:session-lock:";

    private static final int CACHE_REPLAY_CHUNK_CHARS = 8;

    private final ChatAnswerCache answerCache;
    private final ChatTurnGenerator answerGenerator;
    private final ChatTokenBudget budgetGuard;
    private final DistributedLockPort distributedLockPort;
    private final AiProperties aiProperties;
    private final ChatMetrics metrics;

    /**
     * 非流式回答 — 供应商故障不抛异常：有旧回答（stale）就复用、没有就返回统一降级文案，两者都标 degraded 并计降级指标
     * （上抛只会变成 500 + 通用错误码，也与流式路径的错误处理方式对不上）。预算超限等业务异常照旧上抛 4xx，不伪装成降级。
     * 重新生成（{@code regenerate}）只跳过查找：stale 旧回答随每次成功回答无条件刷新，故障时仍拿得到。身份由调用方显式传入（见 {@link #streamAnswer}）。
     */
    public ChatAnswer answer(ChatRequest request, String userId) {
        return answer(request, userId, null);
    }

    /**
     * RAG 有效性对照实验的对照组：{@code allowedTools} 只挂 finish（结束工具），模型拿不到任何检索工具的 schema，
     * 只能凭自身知识作答。其余与生产路径完全同一条（同一方法、同一 prompt、同一评审模型）——
     * 两组唯一的变量是有没有检索工具，效果差异就能归因到检索本身。
     */
    public ChatAnswer answer(ChatRequest request, String userId, @Nullable Set<String> allowedTools) {
        if (!StringUtils.hasText(request.question())) {
            return new ChatAnswer(EMPTY_QUESTION_TEXT, List.of(), request.sessionId(), false);
        }
        // userId / sessionId 写进 MDC：调用日志、工具 trace、Langfuse span 属性都从这一处读取，
        // 方法签名不必为观测多带参数
        try (var _ = AiMdcContext.open(userId, request.sessionId())) {
            return switch (runTurn(request, userId, null, allowedTools)) {
                case TurnResult.Generated generated -> generated.answer();
                case TurnResult.Replayed replayed -> replayed.answer();
                case TurnResult.BudgetExhausted _ -> throw new TokenBudgetExceededException();
                case TurnResult.SessionBusy _ ->
                    new ChatAnswer(SESSION_BUSY_TEXT, List.of(), request.sessionId(), false);
                case TurnResult.BusinessFailed failed -> throw failed.cause();
                case TurnResult.Unavailable _ -> ChatAnswer.unavailable(request.sessionId());
            };
        }
    }

    /**
     * 流式回答（SSE）：step → outcome → token 逐段回调，错误统一走 {@link ChatStreamHandler#onError}。
     * 语义缓存命中与非流式同一规则：按固定块回放 token 并重放 sources 事件（不进工具循环、无 step 事件），
     * 也不碰会话记忆与会话锁 —— 没有需要串行化的共享状态；供应商故障时同样先试旧回答、无才报不可用。
     * <p>
     * 身份必须由调用方显式传入：流式跑在 Controller 提交的另一线程上，{@code SecurityContextHolder} 的
     * ThreadLocal 不会跟过去（读恒为空 —— 偏好不加载、偏好写不进库）；userId 随后经 {@link AiMdcContext}
     * 进 MDC，日志与 Langfuse span 才有用户标识。流末帧用量由 {@link ModelCaller} 记账（本入口只做预算预留，真实记账按供应商回报）。
     */
    public void streamAnswer(ChatRequest request, String userId, ChatStreamHandler handler) {
        if (!StringUtils.hasText(request.question())) {
            handler.onError(EMPTY_QUESTION_TEXT);
            return;
        }
        try (var _ = AiMdcContext.open(userId, request.sessionId())) {
            try {
                switch (runTurn(request, userId, handler, null)) {
                    case TurnResult.Generated generated ->
                        handler.onDone(generated.answer().answer());
                    case TurnResult.Replayed replayed -> replayCached(replayed.answer(), handler);
                    case TurnResult.BudgetExhausted _ -> {
                        log.warn("action=token_budget_exceeded, scenario={}", ModelCallScope.CHAT.budgetScenario());
                        handler.onError(BUDGET_EXHAUSTED_TEXT);
                    }
                    case TurnResult.SessionBusy _ -> handler.onError(SESSION_BUSY_TEXT);
                    case TurnResult.BusinessFailed failed -> {
                        // 业务异常（空回答等）不进 stale 兜底 —— 与非流式「业务异常照旧上抛、不伪装成降级」同一分野；
                        // 流式没有异常通道，用户仍会拿到降级文案，所以照实计入 unavailable
                        recordUnavailableDegradation(request.question(), failed.cause());
                        handler.onError(ChatAnswer.UNAVAILABLE_TEXT);
                    }
                    case TurnResult.Unavailable _ -> handler.onError(ChatAnswer.UNAVAILABLE_TEXT);
                }
            } catch (ChatStreamAbortedException e) {
                // 客户端中途离开（刷新 / 关页）是正常中断而非模型故障：不打 ERROR、不计入 chat.degraded（否则每次刷新都虚高降级率）、不回 onError（事件已无听众）
                log.debug("action=chat_stream_aborted, question={}", request.question());
                metrics.streamAborted();
            }
        }
    }

    /**
     * 一次问答的完整生命周期 — 两条出口共用，差异只在结局怎么交付。
     * <p>
     * 三处顺序都是刻意的：缓存探查在预算预留之前（命中不产生生成费用，不该被预算拦住）；预算预留在会话锁之前
     * （锁等待期间也占住本次调用的额度）；旧回答复用只对非业务异常生效（业务异常说明模型给了不可用结果，
     * 复用旧回答会掩盖问题）。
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
            ChatAnswer stale = answerCache.staleAnswer(userId, request.question());
            if (stale != null) {
                log.warn(
                        "action=chat_degraded, reason=stale, question={}, cause={}",
                        request.question(),
                        e.getMessage());
                metrics.staleDegraded();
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

        /** 缓存命中或故障时的旧回答复用：内容已定稿，需要按块回放（degraded 标记随回答带回）。 */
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
        metrics.sessionBusy();
    }

    private void recordUnavailableDegradation(String question, Exception cause) {
        log.error("action=chat_degraded, reason=unavailable, question={}", question, cause);
        metrics.unavailableDegraded();
    }

    /**
     * 工具循环的时间上限 — 从请求进入起算，先扣掉一次收尾生成的槽位超时：循环跑满后，降级动作本身还要有
     * 整次生成的时间，否则「先降级再生成」依旧会撞上流预算。锁等待与缓存探查都吃这同一份预算。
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
            return answerGenerator.generate(request, userId, handler, allowedTools, deadlineNanos);
        }
        // 同会话串行：load→loop→save 非原子，并发请求会互相串写历史（读到半轮、写丢轮）；per-session
        // 锁把后到请求排队到前一轮完整落盘之后，等待超时按业务提示返回不伪装成降级；无事务上下文，锁在方法返回即释放
        return distributedLockPort.executeWithLocks(
                List.of(SESSION_LOCK_PREFIX + userId + ":" + sessionId),
                aiProperties.chat().sessionLockWaitSeconds(),
                () -> answerGenerator.generate(request, userId, handler, allowedTools, deadlineNanos));
    }
}
