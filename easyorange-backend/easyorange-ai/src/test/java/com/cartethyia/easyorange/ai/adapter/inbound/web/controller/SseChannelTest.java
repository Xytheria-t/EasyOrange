package com.cartethyia.easyorange.ai.adapter.inbound.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.TaskExecutor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 流生命周期的最小检查 —— 完成态容错（TD-022）、保活首帧 / 自取消、执行器分派与无执行器内联。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SseChannel")
class SseChannelTest {

    @Mock
    private ObjectProvider<TaskExecutor> taskExecutors;

    @Test
    @DisplayName("emitter 已完成后再发事件 → 收敛为流中止异常，不抛 IllegalStateException")
    void send_afterComplete_convertsToStreamAborted() {
        SseEmitter emitter = new SseEmitter(1000L);
        emitter.complete();

        assertThatThrownBy(() -> SseChannel.send(
                        emitter, SseEmitter.event().name("token").data("x")))
                .isInstanceOf(ChatStreamAbortedException.class);
    }

    @Test
    @DisplayName("对已完成 emitter 二次 complete 不抛（done / error / 超时 / 异常收尾共用路径）")
    void completeQuietly_afterComplete_doesNotThrow() {
        SseEmitter emitter = new SseEmitter(1000L);
        emitter.complete();

        assertThatNoException().isThrownBy(() -> SseChannel.completeQuietly(emitter));
    }

    @Test
    @DisplayName("未完成 emitter：发送与完成均正常")
    void sendAndComplete_beforeCompletion_works() {
        SseEmitter emitter = new SseEmitter(1000L);

        assertThatNoException()
                .isThrownBy(() -> SseChannel.send(
                        emitter, SseEmitter.event().name("token").data("x")));
        assertThatNoException().isThrownBy(() -> SseChannel.completeQuietly(emitter));
    }

    @Test
    @DisplayName("fail — 推 error 事件后收尾")
    void fail_sendsErrorThenCompletes() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);

        SseChannel.fail(emitter, "稍后再试");

        verify(emitter).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
    }

    @Test
    @DisplayName("fail — 客户端已断开时吞掉写失败，仍收尾")
    void fail_swallowsGoneClient() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IOException("broken pipe")).when(emitter).send(any(SseEmitter.SseEventBuilder.class));

        assertThatNoException().isThrownBy(() -> SseChannel.fail(emitter, "稍后再试"));

        verify(emitter).complete();
    }

    @Test
    @DisplayName("保活首帧立即发（覆盖开流到首个业务事件的空窗）")
    void keepalive_sendsFirstFrameImmediately() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);

        channel(60_000, 60_000).startKeepalive(emitter);

        verify(emitter, timeout(1_000)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    @DisplayName("保活发送失败后任务自取消 —— 跨过数个间隔后仍只有一次发送（防泄漏）")
    void keepalive_sendFailureCancelsTask() throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IllegalStateException("emitter completed"))
                .when(emitter)
                .send(any(SseEmitter.SseEventBuilder.class));

        channel(60_000, 50).startKeepalive(emitter);

        // 首次（也是唯一一次）发送
        verify(emitter, timeout(2_000)).send(any(SseEmitter.SseEventBuilder.class));
        // 静默 6 个间隔再核对：任务若未被异常抑制，此处会看到第 2+ 次发送
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        verify(emitter, times(1)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    @DisplayName("有执行器：流任务提交执行器，不在 servlet 线程内联执行")
    void open_dispatchesBodyToExecutor() {
        List<Runnable> queued = new ArrayList<>();
        when(taskExecutors.getIfAvailable()).thenReturn(queued::add);
        AtomicBoolean ran = new AtomicBoolean();

        channel(60_000, 60_000).open(emitter -> ran.set(true));

        assertThat(ran).isFalse();
        queued.getFirst().run();
        assertThat(ran).isTrue();
    }

    @Test
    @DisplayName("无执行器（极简上下文 / 手工构造）：流任务退回当前线程")
    void open_withoutExecutor_runsInline() {
        when(taskExecutors.getIfAvailable()).thenReturn(null);
        AtomicReference<SseEmitter> seen = new AtomicReference<>();

        SseEmitter emitter = channel(60_000, 60_000).open(seen::set);

        assertThat(seen.get()).isSameAs(emitter);
    }

    private SseChannel channel(long timeoutMs, long keepaliveIntervalMs) {
        return new SseChannel(timeoutMs, keepaliveIntervalMs, taskExecutors);
    }
}
