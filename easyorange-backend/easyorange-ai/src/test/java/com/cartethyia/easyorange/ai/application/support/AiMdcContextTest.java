package com.cartethyia.easyorange.ai.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

@DisplayName("AiMdcContext (AI 调用归属) -> 测试")
class AiMdcContextTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("open 写入 user/session，close 恢复进入前的值（线程复用不串号）")
    void openAndClose_restoresPreviousValues() {
        try (var ignored = AiMdcContext.open("user-1", "sess-1")) {
            assertThat(AiMdcContext.userId()).isEqualTo("user-1");
            assertThat(AiMdcContext.sessionId()).isEqualTo("sess-1");

            try (var nested = AiMdcContext.open("user-2", "sess-2")) {
                assertThat(AiMdcContext.userId()).isEqualTo("user-2");
                assertThat(AiMdcContext.sessionId()).isEqualTo("sess-2");
            }

            assertThat(AiMdcContext.userId()).isEqualTo("user-1");
            assertThat(AiMdcContext.sessionId()).isEqualTo("sess-1");
        }
        assertThat(AiMdcContext.userId()).isNull();
        assertThat(AiMdcContext.sessionId()).isNull();
    }

    @Test
    @DisplayName("machine 主体不落 MDC —— 评估跑批不把消耗记到真实用户头上")
    void machineSubject_isNotAttributed() {
        try (var ignored = AiMdcContext.open("machine", "eval-1")) {
            assertThat(AiMdcContext.userId()).isNull();
            assertThat(AiMdcContext.sessionId()).isEqualTo("eval-1");
        }
    }

    @Test
    @DisplayName("traceId 从既有 MDC 读取（Micrometer Tracing 注入），不做二次生成")
    void traceId_readsExistingMdc() {
        MDC.put("traceId", "4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(AiMdcContext.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }
}
