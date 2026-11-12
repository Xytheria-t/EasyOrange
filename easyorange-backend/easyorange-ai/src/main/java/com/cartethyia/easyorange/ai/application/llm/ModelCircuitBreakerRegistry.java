package com.cartethyia.easyorange.ai.application.llm;

import com.cartethyia.easyorange.ai.config.AiProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 按模型角色持有熔断器 — 一个角色一个实例，首次使用时创建；配置从 {@link AiProperties.Resilience} 读取。
 * <p>
 * 角色键取 `generation` / `embedding` / `decision` / `vision` / `text` / `judge`（生成、向量化 + 四个路由角色），
 * 而不是模型 bean 名：同一角色换供应商后熔断状态跟着角色走，不会因为 bean 名变了把「已打开的熔断」重置成闭合。
 */
@Component
public class ModelCircuitBreakerRegistry {

    private final AiProperties aiProperties;
    private final MeterRegistry meterRegistry;
    private final Map<String, ModelCircuitBreaker> breakers = new ConcurrentHashMap<>();

    public ModelCircuitBreakerRegistry(AiProperties aiProperties, MeterRegistry meterRegistry) {
        this.aiProperties = aiProperties;
        this.meterRegistry = meterRegistry;
    }

    public boolean enabled() {
        return aiProperties.resilience().enabled();
    }

    public ModelCircuitBreaker get(String circuit) {
        return breakers.computeIfAbsent(
                circuit, name -> new ModelCircuitBreaker(name, aiProperties.resilience(), meterRegistry));
    }
}
