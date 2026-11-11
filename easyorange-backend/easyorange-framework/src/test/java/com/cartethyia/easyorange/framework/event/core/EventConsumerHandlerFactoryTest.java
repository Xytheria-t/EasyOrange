package com.cartethyia.easyorange.framework.event.core;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.cartethyia.easyorange.framework.audit.entity.AuditLog;
import com.cartethyia.easyorange.framework.audit.event.AuditLogEvent;
import com.cartethyia.easyorange.framework.event.idempotency.EventIdempotencyChecker;
import com.cartethyia.easyorange.framework.event.metrics.EventMetricsService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

/** 两个工厂方法各对应一种幂等语义 —— 选错会静默关掉去重，故单独钉住。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EventConsumerHandlerFactory 幂等开关")
class EventConsumerHandlerFactoryTest {

    private static final String EVENT_ID = "0196a1c2-0000-7000-8000-000000000001";

    @Mock
    private EventIdempotencyChecker idempotencyChecker;

    private EventConsumerHandlerFactory factory;

    @BeforeEach
    void setUp() {
        factory =
                new EventConsumerHandlerFactory(idempotencyChecker, new EventMetricsService(new SimpleMeterRegistry()));
    }

    @Test
    @DisplayName("默认构造的处理器领取幂等处理权")
    void create_claimsIdempotency() {
        factory.create("TestConsumer").handle(event(), message(), () -> {});

        verify(idempotencyChecker).tryMark(anyString(), anyString());
    }

    @Test
    @DisplayName("无幂等构造的处理器不碰幂等检查器")
    void createWithoutIdempotency_skipsChecker() {
        factory.createWithoutIdempotency("TestConsumer").handle(event(), message(), () -> {});

        verifyNoInteractions(idempotencyChecker);
    }

    private Message message() {
        var props = new MessageProperties();
        props.setMessageId(EVENT_ID);
        return new Message(new byte[0], props);
    }

    private AuditLogEvent event() {
        return new AuditLogEvent(EVENT_ID, AuditLog.builder().title("商品管理-创建").build());
    }
}
