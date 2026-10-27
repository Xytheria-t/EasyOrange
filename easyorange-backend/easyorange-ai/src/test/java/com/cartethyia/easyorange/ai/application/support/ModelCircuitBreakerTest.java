package com.cartethyia.easyorange.ai.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.cartethyia.easyorange.ai.config.AiProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ModelCircuitBreaker (角色熔断) -> 测试")
class ModelCircuitBreakerTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AiProperties.Resilience config = new AiProperties.Resilience(true, 2, 30, 1);
    private final long[] now = {0};

    private ModelCircuitBreaker breaker() {
        return new ModelCircuitBreaker("generation", config, meters, () -> now[0]);
    }

    @Test
    @DisplayName("连续失败到阈值即打开；OPEN 拒绝并不再发起调用")
    void opensAfterThresholdAndRejects() {
        var breaker = breaker();

        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(ModelCircuitBreaker.State.CLOSED);

        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(ModelCircuitBreaker.State.OPEN);
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(meters.counter("easyorange.ai.circuit.rejected", "circuit", "generation")
                        .count())
                .isEqualTo(1.0);
        // 告警 EasyOrangeAiCircuitOpen 读这个 gauge；没有它熔断只活在内存里
        assertThat(meters.find("easyorange.ai.circuit.open")
                        .tag("circuit", "generation")
                        .gauge()
                        .value())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("打开时长到点放行一次半开探测；探测成功闭合")
    void halfOpenProbeSuccessCloses() {
        var breaker = breaker();
        breaker.onFailure();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(ModelCircuitBreaker.State.OPEN);

        now[0] = 30_000_000_000L;
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(ModelCircuitBreaker.State.HALF_OPEN);

        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(ModelCircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("半开探测失败 -> 重新打开，不回到闭合态")
    void halfOpenProbeFailureReopens() {
        var breaker = breaker();
        breaker.onFailure();
        breaker.onFailure();
        now[0] = 30_000_000_000L;
        assertThat(breaker.tryAcquirePermission()).isTrue();

        breaker.onFailure();

        assertThat(breaker.state()).isEqualTo(ModelCircuitBreaker.State.OPEN);
        assertThat(breaker.tryAcquirePermission()).isFalse();
    }
}
