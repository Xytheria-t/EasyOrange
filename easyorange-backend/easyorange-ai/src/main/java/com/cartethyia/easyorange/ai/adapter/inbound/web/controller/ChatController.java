package com.cartethyia.easyorange.ai.adapter.inbound.web.controller;

import com.cartethyia.easyorange.ai.application.chat.ChatAppService;
import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.model.ChatSource;
import com.cartethyia.easyorange.ai.domain.model.ToolCallStepView;
import com.cartethyia.easyorange.ai.domain.model.ToolLoopOutcomeView;
import com.cartethyia.easyorange.ai.domain.port.ChatStreamHandler;
import com.cartethyia.easyorange.common.annotation.SkipRateLimit;
import com.cartethyia.easyorange.common.annotation.SkipRepeatSubmit;
import com.cartethyia.easyorange.common.result.Result;
import com.cartethyia.easyorange.framework.util.SecurityContextUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * AI 对话端点 — 非流式（语义缓存 + Judge 回归同源）与 SSE 流式（打字机效果）。
 * <p>
 * SSE 走 POST + SseEmitter（前端 fetch + ReadableStream 消费，可带 Authorization 头）；事件协议：step（工具循环
 * 每步：工具 + 决策理由 + 观察摘要）/ token（逐字）/ sources / degraded（stale 复用，非实时生成）/ done / error（降级文案）。
 * <p>
 * 流式工作提交到 {@code applicationTaskExecutor}（虚拟线程）而非裸 {@code Thread.ofVirtual()}：后者不继承
 * ThreadLocal，SecurityContext / Observation / MDC 全丢，偏好与 Langfuse 父 trace 在唯一流式路径上静默失效；
 * {@link SkipRepeatSubmit} 豁免防重（对话非写操作，误拦会以 429 打断合法重试）；客户端断开视为正常收尾，不补发 error。
 */
@Slf4j
@SkipRateLimit
@SkipRepeatSubmit
@Tag(name = "AI 对话", description = "多轮工具对话（SSE 流式 + 知识库引用溯源）")
@RestController
@RequestMapping("/api/ai/chat")
public class ChatController {

    private final ChatAppService chatService;
    private final SseKeepalive sseKeepalive;
    private final long streamTimeoutMs;
    private final ObjectProvider<TaskExecutor> taskExecutors;

    public ChatController(
            ChatAppService chatService,
            SseKeepalive sseKeepalive,
            AiProperties aiProperties,
            @Qualifier("applicationTaskExecutor") ObjectProvider<TaskExecutor> taskExecutors) {
        this.chatService = chatService;
        this.sseKeepalive = sseKeepalive;
        this.streamTimeoutMs = aiProperties.stream().timeoutMs();
        this.taskExecutors = taskExecutors;
    }

    @PostMapping
    @Operation(summary = "非流式问答：语义缓存优先，模型故障回退 stale 旧回答或降级文案")
    public Result<ChatAnswer> chat(@Valid @RequestBody ChatRequest request) {
        return Result.success(chatService.answer(
                request, SecurityContextUtil.getUserContextOrThrow().userId()));
    }

    @PostMapping("/stream")
    @Operation(summary = "SSE 流式问答，推 step / token / sources 等事件，身份取自登录态")
    public SseEmitter stream(@Valid @RequestBody ChatRequest request) {
        // 登录身份在 servlet 线程解析（此时 SecurityContext 还在），缺失即 401 —— 身份是硬前置不静默降级；
        // 显式带进流式线程，执行器不传播上下文时偏好与 trace 的 userId 也照常归属
        String userId = SecurityContextUtil.getUserContextOrThrow().userId();
        SseEmitter emitter = new SseEmitter(streamTimeoutMs);
        sseKeepalive.start(emitter);
        // 超时 / 传输错误统一安静收尾，否则超时走 AsyncRequestTimeoutException 落 GlobalExceptionHandler
        // 的 system_error 兜底——把流终止误记成服务故障。超时是总预算（自开流起算，不随事件重置）：
        // 客户端放弃（刷新、关页、代理掐线）与服务端预算到点掐掉慢流走同一条路径，对客户端都是
        // 「连接中断」。onTimeout 里 complete 后容器不再抛超时异常
        emitter.onTimeout(() -> completeQuietly(emitter));
        emitter.onError(e -> {
            log.debug("sse emitter error, client gone", e);
            completeQuietly(emitter);
        });
        Runnable task = () -> runStream(emitter, request, userId);
        var executor = taskExecutors.getIfAvailable();
        // 取不到执行器（极简上下文 / 手工构造）才退回当前线程 —— 正式装配绝不能走这条，否则 emitter
        // 拖到流结束才返回，事件积压成一次性回放，SSE 退化成同步接口
        if (executor == null) {
            task.run();
        } else {
            executor.execute(task);
        }
        return emitter;
    }

    private void runStream(SseEmitter emitter, ChatRequest request, String userId) {
        try {
            chatService.streamAnswer(request, userId, new ChatStreamHandler() {
                @Override
                public void onStep(ToolCallStepView step) {
                    send(emitter, SseEmitter.event().name("step").data(step));
                }

                @Override
                public void onLoopOutcome(ToolLoopOutcomeView outcome) {
                    send(emitter, SseEmitter.event().name("outcome").data(outcome));
                }

                @Override
                public void onDegraded() {
                    // stale 复用不是实时生成：正文照常回放，前端据此标注，别把旧回答当成本次模型输出
                    send(emitter, SseEmitter.event().name("degraded").data(true));
                }

                @Override
                public void onToken(String token) {
                    send(emitter, SseEmitter.event().name("token").data(token));
                }

                @Override
                public void onSources(List<ChatSource> sources) {
                    send(emitter, SseEmitter.event().name("sources").data(sources));
                }

                @Override
                public void onDone(String fullAnswer) {
                    send(emitter, SseEmitter.event().name("done").data(fullAnswer));
                    completeQuietly(emitter);
                }

                @Override
                public void onError(String message) {
                    send(emitter, SseEmitter.event().name("error").data(message));
                    completeQuietly(emitter);
                }
            });
        } catch (ChatStreamAbortedException e) {
            // 客户端断开（含 emitter 已完成：中途刷新 / 连发竞态）— 静默收尾，不补发 error
            completeQuietly(emitter);
        } catch (Exception e) {
            // 适配层兜底（业务异常已由 streamAnswer 内部路由到 onError）
            sendError(emitter);
            completeQuietly(emitter);
        }
    }

    /**
     * 发送单个 SSE 事件 — 客户端断开（IOException）与 emitter 已完成（{@code ResponseBodyEmitter has already
     * completed}，TD-022：中途离开 / 连发时对已完成 emitter 继续写入）都收敛为 {@link ChatStreamAbortedException}
     * 终止流；该异常由 ai 侧 {@code streamAnswer} 识别为「客户端离开」静默收尾，不记模型降级。
     */
    static void send(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        try {
            emitter.send(event);
        } catch (IOException e) {
            throw new ChatStreamAbortedException(e);
        } catch (IllegalStateException e) {
            log.debug("sse emitter already completed, abort stream", e);
            throw new ChatStreamAbortedException(e);
        }
    }

    /** 完成 emitter — 已完成时的二次 complete 同样只降 debug（onDone/onError/异常收尾共用）。 */
    static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException e) {
            log.debug("sse emitter already completed", e);
        }
    }

    private static void sendError(SseEmitter emitter) {
        try {
            emitter.send(SseEmitter.event().name("error").data(ChatAnswer.UNAVAILABLE_TEXT));
        } catch (IOException | IllegalStateException ignored) {
            // 客户端已断开 / emitter 已完成
        }
    }
}
