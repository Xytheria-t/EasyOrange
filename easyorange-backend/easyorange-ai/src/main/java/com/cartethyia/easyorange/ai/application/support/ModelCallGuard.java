package com.cartethyia.easyorange.ai.application.support;

import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.exception.ModelCircuitOpenException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * 模型调用的熔断闸门 — 唯一把「供应商异常」翻译成「快速失败 / 切备用模型」的地方。
 * <p>
 * 在链路里的位置：{@code ModelCaller} 的每个供应商调用都从这里出。生成链路带 fallback（配置了
 * {@code easyorange.ai.routing.fallback-model} 才生效），决策 / 视觉 / 评审 / Embedding 只快速失败不换模型 ——
 * 换评审员会改变评分口径，换决策模型会让路由评估不可比。
 * <p>
 * 流式调用没有 fallback：token 已经推给客户端后再换模型会重复输出。客户端主动断流（{@link ChatStreamAbortedException}）
 * 不算供应商失败，不计入熔断。
 */
@Component
public class ModelCallGuard {

    private final ModelCircuitBreakerRegistry registry;
    private final MeterRegistry meterRegistry;

    public ModelCallGuard(ModelCircuitBreakerRegistry registry, MeterRegistry meterRegistry) {
        this.registry = registry;
        this.meterRegistry = meterRegistry;
    }

    /** 非流式调用：熔断打开或主模型失败时，有 fallback 就走备用，否则原样抛。 */
    public <T> T execute(String circuit, Supplier<T> primary, @Nullable Supplier<T> fallback) {
        if (!registry.enabled()) {
            return primary.get();
        }
        var breaker = registry.get(circuit);
        if (!breaker.tryAcquirePermission()) {
            return fallback(circuit, fallback);
        }
        try {
            T result = primary.get();
            breaker.onSuccess();
            return result;
        } catch (RuntimeException e) {
            breaker.onFailure();
            if (fallback != null) {
                return fallback(circuit, fallback);
            }
            throw e;
        }
    }

    /** 流式调用：只做前置快速失败 + 结果上报，不做 fallback（已推送的 token 无法撤回）。 */
    public <T> T executeStreaming(String circuit, Supplier<T> primary) {
        if (!registry.enabled()) {
            return primary.get();
        }
        var breaker = registry.get(circuit);
        if (!breaker.tryAcquirePermission()) {
            throw new ModelCircuitOpenException(circuit);
        }
        try {
            T result = primary.get();
            breaker.onSuccess();
            return result;
        } catch (ChatStreamAbortedException e) {
            throw e;
        } catch (RuntimeException e) {
            breaker.onFailure();
            throw e;
        }
    }

    private <T> T fallback(String circuit, @Nullable Supplier<T> fallback) {
        if (fallback == null) {
            throw new ModelCircuitOpenException(circuit);
        }
        meterRegistry
                .counter("easyorange.ai.circuit.fallback", "circuit", circuit)
                .increment();
        return fallback.get();
    }
}
