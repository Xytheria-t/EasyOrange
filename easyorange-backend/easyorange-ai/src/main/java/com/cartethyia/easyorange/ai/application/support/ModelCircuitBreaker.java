package com.cartethyia.easyorange.ai.application.support;

import com.cartethyia.easyorange.ai.config.AiProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 单个模型角色的轻量熔断器 — CLOSED / OPEN / HALF_OPEN 三态，连续失败到阈值即打开，打开时长后放行一次探测。
 * <p>
 * 为什么不用 Resilience4j：全仓只需要「按模型角色快速失败」这一条能力，一个状态机 + 三个计数器比引入
 * 一整套依赖更小；失败判定只由调用方在供应商异常时上报，业务异常（空回答 / JSON 解析失败）不计入。
 * <p>
 * 并发口径：每个角色一个实例、方法级 synchronized，临界区只有几个计数操作；高频时按角色分锁已经够用。
 * 阈值是连续失败数，不是滑动窗口失败率（ponytail: 连续失败阈值，流量上来后要更细的失败率窗口再换）。
 */
public final class ModelCircuitBreaker {

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int failureThreshold;
    private final long openNanos;
    private final int halfOpenProbes;
    private final LongSupplier nanoClock;
    private final Counter failureCounter;
    private final Counter rejectedCounter;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private long openedAtNanos;
    private final AtomicInteger halfOpenInFlight = new AtomicInteger();

    public ModelCircuitBreaker(String circuit, AiProperties.Resilience config, MeterRegistry meterRegistry) {
        this(circuit, config, meterRegistry, System::nanoTime);
    }

    /** 测试注入可控时钟，半开探测不用 sleep。 */
    ModelCircuitBreaker(
            String circuit, AiProperties.Resilience config, MeterRegistry meterRegistry, LongSupplier nanoClock) {
        this.failureThreshold = config.failureThreshold();
        this.openNanos = config.openSeconds() * 1_000_000_000L;
        this.halfOpenProbes = config.halfOpenProbes();
        this.nanoClock = nanoClock;
        this.failureCounter = meterRegistry.counter("easyorange.ai.circuit.failures", "circuit", circuit);
        this.rejectedCounter = meterRegistry.counter("easyorange.ai.circuit.rejected", "circuit", circuit);
        Gauge.builder("easyorange.ai.circuit.open", this, breaker -> breaker.isOpen() ? 1 : 0)
                .description("模型角色熔断是否打开（1 = 快速失败中）")
                .tag("circuit", circuit)
                .register(meterRegistry);
    }

    /** 是否放行本次调用；OPEN 到点自动转 HALF_OPEN 并放行一次探测。 */
    public synchronized boolean tryAcquirePermission() {
        return switch (state) {
            case CLOSED -> true;
            case OPEN -> {
                if (nanoClock.getAsLong() - openedAtNanos >= openNanos) {
                    state = State.HALF_OPEN;
                    halfOpenInFlight.set(1);
                    yield true;
                }
                rejectedCounter.increment();
                yield false;
            }
            case HALF_OPEN -> {
                if (halfOpenInFlight.get() < halfOpenProbes) {
                    halfOpenInFlight.incrementAndGet();
                    yield true;
                }
                rejectedCounter.increment();
                yield false;
            }
        };
    }

    /** 调用成功：半开探测数归零后闭合；闭合态清零连续失败。OPEN 中迟到的成功不改变状态。 */
    public synchronized void onSuccess() {
        if (state == State.HALF_OPEN) {
            if (halfOpenInFlight.decrementAndGet() <= 0) {
                state = State.CLOSED;
                consecutiveFailures = 0;
            }
        } else if (state == State.CLOSED) {
            consecutiveFailures = 0;
        }
    }

    /** 调用失败：半开态一次失败直接重新打开；闭合态累计到阈值打开。 */
    public synchronized void onFailure() {
        failureCounter.increment();
        if (state == State.HALF_OPEN) {
            open();
            return;
        }
        if (state == State.CLOSED && ++consecutiveFailures >= failureThreshold) {
            open();
        }
    }

    public synchronized State state() {
        return state;
    }

    public synchronized boolean isOpen() {
        return state == State.OPEN;
    }

    private void open() {
        state = State.OPEN;
        openedAtNanos = nanoClock.getAsLong();
        halfOpenInFlight.set(0);
        consecutiveFailures = failureThreshold;
    }
}
