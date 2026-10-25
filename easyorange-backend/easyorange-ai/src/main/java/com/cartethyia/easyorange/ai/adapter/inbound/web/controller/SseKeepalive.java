package com.cartethyia.easyorange.ai.adapter.inbound.web.controller;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 空闲保活 — 服务端长静默段（视觉预识别、会话锁等待均无业务事件可发）期间周期发注释帧：
 * 重置前端「无进展」超时（小于静默段上限，会把健康流误杀）并防代理掐空闲连接。注释帧
 * （{@code : keep-alive}）前端解析器已兼容，业务事件协议零改动。
 * <p>
 * 共享单线程调度器：保活帧是十几字节写，无并发压力；{@code ResponseBodyEmitter.send} 内部有
 * 写锁，与流线程的 token / step 并发安全。发送失败即抛——{@code scheduleWithFixedDelay} 对抛异常
 * 的任务按 JDK 语义抑制后续执行，恰好等价于随流终止自清理，无需句柄回传给各收尾路径。
 */
@Component
class SseKeepalive {

    private static final long INTERVAL_MS = 15_000;

    private final ScheduledExecutorService scheduler;
    private final long intervalMs;

    SseKeepalive() {
        this(INTERVAL_MS);
    }

    SseKeepalive(long intervalMs) {
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sse-keepalive");
            thread.setDaemon(true);
            return thread;
        });
        this.intervalMs = intervalMs;
    }

    /** 首帧立即发（覆盖开流到首个业务事件的空窗），此后按固定间隔续发直到流终止。 */
    void start(SseEmitter emitter) {
        scheduler.scheduleWithFixedDelay(
                () -> {
                    try {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    } catch (Exception e) {
                        // 抛出 = 本任务后续执行被抑制 = 随流终止自取消；吞掉则任务永久泄漏
                        throw new IllegalStateException("sse keepalive stop", e);
                    }
                },
                0,
                intervalMs,
                TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }
}
