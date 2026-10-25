package com.cartethyia.easyorange.ai.adapter.inbound.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 保活线程的最小检查 —— 首帧立即发出（覆盖开流到首个业务事件的空窗），以及发送失败后
 * 自取消（异常抑制 {@code scheduleWithFixedDelay} 后续执行，任务不随流泄漏）。
 */
@DisplayName("SseKeepalive")
class SseKeepaliveTest {

    @Test
    @DisplayName("首帧立即发出")
    void start_sendsFirstFrameImmediately() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        var keepalive = new SseKeepalive(60_000);

        keepalive.start(emitter);

        verify(emitter, timeout(1_000)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    @DisplayName("发送失败后任务自取消 —— 跨过数个间隔后仍只有一次发送（防泄漏）")
    void start_sendFailureCancelsTask() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IllegalStateException("emitter completed"))
                .when(emitter)
                .send(any(SseEmitter.SseEventBuilder.class));
        var keepalive = new SseKeepalive(50);

        keepalive.start(emitter);

        // 首次（也是唯一一次）发送
        verify(emitter, timeout(2_000)).send(any(SseEmitter.SseEventBuilder.class));
        // 静默 6 个间隔再核对：任务若未被异常抑制，此处会看到第 2+ 次发送
        Thread.yield();
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        verify(emitter, times(1)).send(any(SseEmitter.SseEventBuilder.class));
    }
}
