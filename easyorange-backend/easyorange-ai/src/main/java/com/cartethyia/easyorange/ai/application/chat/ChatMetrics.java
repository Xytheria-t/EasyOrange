package com.cartethyia.easyorange.ai.application.chat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * 问答链路的观测副产物 —— 指标名与 tag 契约集中在此，编排层只调方法、不持名字。
 * <p>
 * 降级按 {@code reason} 拆两个实例：tag 值是监控面板的过滤键，改字段名可以、改 tag 值不行。
 * 构造期注册，热路径零查找；{@link #turn} 的延迟分布是对外引用延迟数字的唯一指标源，
 * 缓存命中、空问题与失败轮不进分布，否则 p95 与真实生成延迟不可比。
 */
@Component
public class ChatMetrics {

    private static final String DEGRADED_METRIC = "easyorange.ai.chat.degraded";

    private static final String SESSION_BUSY_METRIC = "easyorange.ai.chat.session.busy";

    private static final String STREAM_ABORTED_METRIC = "easyorange.ai.chat.stream.aborted";

    private static final String TURN_DURATION_METRIC = "easyorange.ai.chat.turn.duration";

    private final Counter staleDegraded;

    private final Counter unavailableDegraded;

    private final Counter sessionBusy;

    private final Counter streamAborted;

    private final Timer turnDuration;

    public ChatMetrics(MeterRegistry meterRegistry) {
        this.staleDegraded = meterRegistry.counter(DEGRADED_METRIC, "reason", "stale");
        this.unavailableDegraded = meterRegistry.counter(DEGRADED_METRIC, "reason", "unavailable");
        this.sessionBusy = meterRegistry.counter(SESSION_BUSY_METRIC);
        this.streamAborted = meterRegistry.counter(STREAM_ABORTED_METRIC);
        this.turnDuration = Timer.builder(TURN_DURATION_METRIC)
                .description("一次成功问答的端到端耗时（循环 + 生成 + 落盘，不含缓存命中、锁等待与失败轮）")
                .publishPercentileHistogram()
                .register(meterRegistry);
    }

    /** 供应商故障但复用旧回答（STALE）。 */
    public void staleDegraded() {
        staleDegraded.increment();
    }

    /** 故障且无旧回答可复用（UNAVAILABLE）。 */
    public void unavailableDegraded() {
        unavailableDegraded.increment();
    }

    /** 同会话并发被锁挡下。 */
    public void sessionBusy() {
        sessionBusy.increment();
    }

    /** 客户端中途离开 —— 正常中断，不计入降级率。 */
    public void streamAborted() {
        streamAborted.increment();
    }

    /** 记一次成功问答的端到端耗时。 */
    public void turn(long nanos) {
        turnDuration.record(nanos, TimeUnit.NANOSECONDS);
    }
}
