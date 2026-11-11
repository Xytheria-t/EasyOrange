package com.cartethyia.easyorange.framework.event.core;

import com.cartethyia.easyorange.framework.event.idempotency.EventIdempotencyChecker;
import com.cartethyia.easyorange.framework.event.metrics.EventMetricsService;
import org.springframework.stereotype.Component;

/**
 * 消费者处理壳的装配点 —— 幂等检查与指标采集由容器注入，消费者只交出自身身份。
 * <p>
 * 消费者各自 {@code new} 会把这两项实现焊死在每个监听器里，换实现或测试替身要逐个改构造器；
 * 处理器持有 {@code consumerId}（日志与幂等命名空间的一部分），故按消费者各取一份实例、不作单例。
 */
@Component
public class EventConsumerHandlerFactory {

    private final EventIdempotencyChecker idempotencyChecker;
    private final EventMetricsService metricsService;

    public EventConsumerHandlerFactory(EventIdempotencyChecker idempotencyChecker, EventMetricsService metricsService) {
        this.idempotencyChecker = idempotencyChecker;
        this.metricsService = metricsService;
    }

    public EventConsumerHandler create(String consumerId) {
        return new EventConsumerHandler(consumerId, idempotencyChecker, metricsService);
    }

    /** 指标、审计、广播类消费重复执行无害，去重反而可能把瞬断短路成静默丢失。 */
    public EventConsumerHandler createWithoutIdempotency(String consumerId) {
        return new EventConsumerHandler(consumerId, idempotencyChecker, metricsService, false);
    }
}
