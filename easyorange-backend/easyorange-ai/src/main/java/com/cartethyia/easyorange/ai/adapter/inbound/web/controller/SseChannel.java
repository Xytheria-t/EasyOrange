package com.cartethyia.easyorange.ai.adapter.inbound.web.controller;

import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 流的进程内生命周期 — 建 emitter（超时即整条流的总预算）、提交流任务、周期发注释帧、超时与传输
 * 错误安静收尾。{@link #send} / {@link #fail} 是端点共用的写入口，事件名与负载由端点自己给。
 * <p>
 * 保活覆盖长静默段（视觉预识别、会话锁等待期间都没有业务事件可发）：既重置前端「无进展」超时（小于
 * 静默段上限会误杀健康流），也防代理掐空闲连接；注释帧前端解析器已兼容，业务事件协议零改动。
 * <p>
 * 与两个流式端点同包、保持 package-private：使用者只有它们，收紧可见性比目录整齐更值（ponytail: 出现
 * 跨包 / 跨模块使用方时上移 {@code web/}，那时 {@code Channel} 这个名也得跟着换）。
 */
@Slf4j
@Component
class SseChannel {

    private static final long KEEPALIVE_INTERVAL_MS = 15_000;

    /** 共享单线程调度器：保活帧是十几字节写，无并发压力；{@code ResponseBodyEmitter.send} 内部有写锁。 */
    private final ScheduledExecutorService keepalive;

    private final long keepaliveIntervalMs;
    private final long timeoutMs;

    /**
     * {@code applicationTaskExecutor}（虚拟线程）而非裸 {@code Thread.ofVirtual()}：后者不继承 ThreadLocal，
     * SecurityContext / Observation / MDC 全丢，偏好与 Langfuse 父 trace 会在唯一流式路径上静默失效。
     */
    private final ObjectProvider<TaskExecutor> taskExecutors;

    // 两个构造器（第二个是测试入口），注解指明装配用的是哪个
    @Autowired
    SseChannel(
            AiProperties aiProperties,
            @Qualifier("applicationTaskExecutor") ObjectProvider<TaskExecutor> taskExecutors) {
        this(aiProperties.stream().timeoutMs(), KEEPALIVE_INTERVAL_MS, taskExecutors);
    }

    /** 测试入口：流预算与保活间隔可注入。 */
    SseChannel(long timeoutMs, long keepaliveIntervalMs, ObjectProvider<TaskExecutor> taskExecutors) {
        this.timeoutMs = timeoutMs;
        this.keepaliveIntervalMs = keepaliveIntervalMs;
        this.taskExecutors = taskExecutors;
        this.keepalive = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sse-keepalive");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 开流并提交流任务 — body 收到的 emitter 已挂好保活与安静收尾。
     * <p>
     * 取不到执行器（极简上下文 / 手工构造）才退回当前线程：正式装配绝不能走这条，否则 emitter 拖到流结束
     * 才返回，事件积压成一次性回放，SSE 退化成同步接口。
     */
    SseEmitter open(Consumer<SseEmitter> body) {
        SseEmitter emitter = new SseEmitter(timeoutMs);
        startKeepalive(emitter);
        // 超时 / 传输错误统一安静收尾，否则超时走 AsyncRequestTimeoutException 落 GlobalExceptionHandler
        // 的 system_error 兜底——把流终止误记成服务故障。超时是总预算（自开流起算，不随事件重置）：
        // 客户端放弃（刷新、关页、代理掐线）与服务端预算到点掐掉慢流走同一条路径
        emitter.onTimeout(() -> completeQuietly(emitter));
        emitter.onError(e -> {
            log.debug("sse emitter error, client gone", e);
            completeQuietly(emitter);
        });
        Runnable task = () -> body.accept(emitter);
        TaskExecutor executor = taskExecutors.getIfAvailable();
        if (executor == null) {
            task.run();
        } else {
            executor.execute(task);
        }
        return emitter;
    }

    /** 首帧立即发（覆盖开流到首个业务事件的空窗），此后按固定间隔续发直到流终止。 */
    void startKeepalive(SseEmitter emitter) {
        keepalive.scheduleWithFixedDelay(
                () -> {
                    try {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    } catch (Exception e) {
                        // 抛出 = 本任务后续执行被抑制 = 随流终止自取消；吞掉则任务永久泄漏
                        throw new IllegalStateException("sse keepalive stop", e);
                    }
                },
                0,
                keepaliveIntervalMs,
                TimeUnit.MILLISECONDS);
    }

    /**
     * 发送单个事件 — 客户端断开（IOException）与 emitter 已完成（{@code ResponseBodyEmitter has already
     * completed}，TD-022：中途离开 / 连发时对已完成 emitter 继续写入）都收敛为
     * {@link ChatStreamAbortedException}，服务侧识别为「客户端离开」静默收尾，不记模型降级。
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

    /** 事件名与负载分参传入 —— 省略 {@code SseEmitter.event()} 的构建噪音，协议仍由端点持有。 */
    static void send(SseEmitter emitter, String name, Object data) {
        send(emitter, SseEmitter.event().name(name).data(data));
    }

    /** 完成 emitter — 已完成时的二次 complete 同样只降 debug（done / error / 超时 / 异常收尾共用）。 */
    static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException e) {
            log.debug("sse emitter already completed", e);
        }
    }

    /** 推 error 事件并收尾 — 客户端已断开时写失败照常忽略，异常文案面向用户，不是服务故障。 */
    static void fail(SseEmitter emitter, String message) {
        try {
            emitter.send(SseEmitter.event().name("error").data(message));
        } catch (IOException | IllegalStateException ignored) {
            // 客户端已断开 / emitter 已完成
        }
        completeQuietly(emitter);
    }

    @PreDestroy
    void shutdown() {
        keepalive.shutdownNow();
    }
}
