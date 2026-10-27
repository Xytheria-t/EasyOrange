package com.cartethyia.easyorange.ai.application.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cartethyia.easyorange.ai.adapter.outbound.budget.InMemoryTokenBudgetStore;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.exception.ModelCircuitOpenException;
import com.cartethyia.easyorange.ai.domain.port.ModelCallLogPort;
import com.cartethyia.easyorange.ai.testsupport.PropertyBindings;
import com.cartethyia.easyorange.ai.testsupport.TestModelCaller;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

@ExtendWith(MockitoExtension.class)
@DisplayName("ModelCaller 熔断 / 主备 -> 测试")
class ModelCallerResilienceTest {

    @Mock
    private ChatModel primary;

    @Mock
    private ChatModel fallback;

    @Mock
    private ModelRouter modelRouter;

    @Mock
    private ModelCallLogPort callLogPort;

    private ModelCaller modelCaller;

    @BeforeEach
    void setUp() {
        var properties = PropertyBindings.bind(
                AiProperties.class,
                "resilience.failure-threshold",
                "2",
                "resilience.open-seconds",
                "60",
                "routing.fallback-model",
                "fallbackChatModel");
        lenient().when(modelRouter.hasFallback()).thenReturn(true);
        lenient().when(modelRouter.chooseFallback()).thenReturn(Optional.of(fallback));
        modelCaller = TestModelCaller.create(callLogPort, new InMemoryTokenBudgetStore(), properties, modelRouter);
    }

    @Test
    @DisplayName("主模型失败 -> 切备用模型；连续失败后熔断打开，后续请求不再打主模型")
    void generationFailsOverAndThenFastFails() {
        when(primary.call(any(Prompt.class))).thenThrow(new RuntimeException("timeout"));
        when(fallback.call(any(Prompt.class))).thenReturn(textResponse("fallback"));

        assertThat(modelCaller.callText(primary, ModelCallScope.CHAT, "system", "q1"))
                .isEqualTo("fallback");
        assertThat(modelCaller.callText(primary, ModelCallScope.CHAT, "system", "q2"))
                .isEqualTo("fallback");
        // 第三次：主模型已熔断，不再发起调用，直接走备用
        assertThat(modelCaller.callText(primary, ModelCallScope.CHAT, "system", "q3"))
                .isEqualTo("fallback");

        verify(primary, times(2)).call(any(Prompt.class));
        verify(fallback, times(3)).call(any(Prompt.class));
    }

    @Test
    @DisplayName("主模型失败切备用 -> fallback 计数（告警按 circuit 归因备用是否接管）")
    void fallbackTakeoverIsCounted() {
        var meters = new SimpleMeterRegistry();
        var properties = PropertyBindings.bind(AiProperties.class, "resilience.failure-threshold", "2");
        var guard = new ModelCallGuard(new ModelCircuitBreakerRegistry(properties, meters), meters);

        assertThat(guard.execute(
                        "generation",
                        () -> {
                            throw new RuntimeException("timeout");
                        },
                        () -> "fallback"))
                .isEqualTo("fallback");
        assertThat(meters.counter("easyorange.ai.circuit.fallback", "circuit", "generation")
                        .count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("fallback 配了但 bean 缺失：主模型健康时不受影响，不提前解析备用 bean")
    void missingFallbackBean_doesNotBreakHealthyPrimary() {
        var properties = PropertyBindings.bind(
                AiProperties.class, "resilience.failure-threshold", "2", "routing.fallback-model", "missingChatModel");
        lenient().when(modelRouter.chooseFallback()).thenThrow(new IllegalStateException("missing bean"));
        var caller = TestModelCaller.create(callLogPort, new InMemoryTokenBudgetStore(), properties, modelRouter);
        when(primary.call(any(Prompt.class))).thenReturn(textResponse("ok"));

        assertThat(caller.callText(primary, ModelCallScope.CHAT, "system", "q")).isEqualTo("ok");
        verify(modelRouter, never()).chooseFallback();
    }

    @Test
    @DisplayName("流式调用熔断打开后快速失败，且不尝试 fallback（已推送 token 无法撤回）")
    void streamingFastFailsWithoutFallbackAfterThreshold() {
        when(primary.stream(any(Prompt.class))).thenReturn(Flux.error(new RuntimeException("timeout")));

        assertThatThrownBy(() -> modelCaller.callTextStream(primary, ModelCallScope.CHAT, "system", "q1", t -> {}))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> modelCaller.callTextStream(primary, ModelCallScope.CHAT, "system", "q2", t -> {}))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> modelCaller.callTextStream(primary, ModelCallScope.CHAT, "system", "q3", t -> {}))
                .isInstanceOf(ModelCircuitOpenException.class);

        verify(primary, times(2)).stream(any(Prompt.class));
        verify(fallback, never()).stream(any(Prompt.class));
    }

    @Test
    @DisplayName("客户端主动断流不算供应商失败 —— 不计入熔断，后续请求照常调用主模型")
    void clientAbortDoesNotTripBreaker() {
        when(primary.stream(any(Prompt.class)))
                .thenReturn(Flux.just(textResponse("半截"))
                        .concatWith(
                                Flux.error(new ChatStreamAbortedException(new java.io.IOException("client gone")))));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> modelCaller.callTextStream(primary, ModelCallScope.CHAT, "system", "q", t -> {}))
                    .isInstanceOf(ChatStreamAbortedException.class);
        }

        verify(primary, times(3)).stream(any(Prompt.class));
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
