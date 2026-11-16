package com.cartethyia.easyorange.ai.adapter.inbound.web.controller;

import com.cartethyia.easyorange.ai.application.chat.ChatAppService;
import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.toolcall.ChatStreamHandler;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.model.ChatSource;
import com.cartethyia.easyorange.ai.domain.model.ToolCallStepView;
import com.cartethyia.easyorange.ai.domain.model.ToolLoopOutcomeView;
import com.cartethyia.easyorange.common.annotation.SkipRateLimit;
import com.cartethyia.easyorange.common.annotation.SkipRepeatSubmit;
import com.cartethyia.easyorange.common.result.Result;
import com.cartethyia.easyorange.framework.util.SecurityContextUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * AI 对话端点 — 非流式（语义缓存 + Judge 回归同源）与 SSE 流式（打字机效果）。
 * <p>
 * 事件协议：step（工具循环每步：工具 + 决策理由 + 观察摘要）/ token（逐字）/ sources / degraded（stale
 * 复用，非实时生成）/ done / error（降级文案）。{@link SkipRepeatSubmit} 豁免防重（对话非写操作，误拦会以
 * 429 打断合法重试）；客户端断开视为正常收尾，不补发 error。
 */
@SkipRateLimit
@SkipRepeatSubmit
@Tag(name = "AI 对话", description = "多轮工具对话（SSE 流式 + 知识库引用溯源）")
@RestController
@RequestMapping("/api/ai/chat")
public class ChatController {

    private final ChatAppService chatService;
    private final SseChannel sseChannel;

    ChatController(ChatAppService chatService, SseChannel sseChannel) {
        this.chatService = chatService;
        this.sseChannel = sseChannel;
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
        return sseChannel.open(emitter -> runStream(emitter, request, userId));
    }

    private void runStream(SseEmitter emitter, ChatRequest request, String userId) {
        try {
            chatService.streamAnswer(request, userId, chatHandler(emitter));
        } catch (ChatStreamAbortedException e) {
            // 客户端断开（含 emitter 已完成：中途刷新 / 连发竞态）— 静默收尾，不补发 error
            SseChannel.completeQuietly(emitter);
        } catch (Exception e) {
            // 适配层兜底（业务异常已由 streamAnswer 内部路由到 onError）
            SseChannel.fail(emitter, ChatAnswer.UNAVAILABLE_TEXT);
        }
    }

    /** 领域事件 → SSE 事件名，协议只在端点这一层：服务侧不认识 SseEmitter。 */
    private ChatStreamHandler chatHandler(SseEmitter emitter) {
        return new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {
                SseChannel.send(emitter, SseEmitter.event().name("step").data(step));
            }

            @Override
            public void onLoopOutcome(ToolLoopOutcomeView outcome) {
                SseChannel.send(emitter, SseEmitter.event().name("outcome").data(outcome));
            }

            @Override
            public void onDegraded() {
                // stale 复用不是实时生成：正文照常回放，前端据此标注，别把旧回答当成本次模型输出
                SseChannel.send(emitter, SseEmitter.event().name("degraded").data(true));
            }

            @Override
            public void onToken(String token) {
                SseChannel.send(emitter, SseEmitter.event().name("token").data(token));
            }

            @Override
            public void onSources(List<ChatSource> sources) {
                SseChannel.send(emitter, SseEmitter.event().name("sources").data(sources));
            }

            @Override
            public void onDone(String fullAnswer) {
                SseChannel.send(emitter, SseEmitter.event().name("done").data(fullAnswer));
                SseChannel.completeQuietly(emitter);
            }

            @Override
            public void onError(String message) {
                SseChannel.fail(emitter, message);
            }
        };
    }
}
