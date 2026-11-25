package com.cartethyia.easyorange.ai.application.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.cartethyia.easyorange.ai.application.llm.TokenBudgetGuard;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.port.TokenBudgetStorePort;
import com.cartethyia.easyorange.ai.testsupport.PropertyBindings;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChatTokenBudget (对话日预算前置判定) -> 测试")
class ChatTokenBudgetTest {

    @Mock
    private TokenBudgetStorePort budgetStore;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    @DisplayName("used + maxPerCall 越过日限即 true，未越即 false（循环中途只读检查与预留共用同一判据）")
    void exhausted_acrossDailyLimit() {
        when(budgetStore.getTodayUsage("chat")).thenReturn(Optional.of(usage(299_000)));
        var guard = guard(PropertyBindings.bind(AiProperties.class));
        assertThat(guard.exhausted()).isTrue();
        assertThat(meterRegistry
                        .get("easyorange.ai.budget.utilization")
                        .tag("scenario", "chat")
                        .gauge()
                        .value())
                .isEqualTo(99.0);

        when(budgetStore.getTodayUsage("chat")).thenReturn(Optional.of(usage(1000)));
        assertThat(guard.exhausted()).isFalse();
    }

    @Test
    @DisplayName("场景配置优先于兜底常量：yaml 把日限调到 1 万，用量 2 万即超限")
    void exhausted_configOverridesFallback() {
        var properties = PropertyBindings.bind(
                AiProperties.class,
                "budget.scenarios.chat.max-tokens-per-call",
                "1500",
                "budget.scenarios.chat.daily-token-limit",
                "10000");
        when(budgetStore.getTodayUsage("chat")).thenReturn(Optional.of(usage(20_000)));

        assertThat(guard(properties).exhausted()).isTrue();
    }

    @Test
    @DisplayName("场景配置缺失 -> 走与 @TokenBudget 注解同值的兜底（不静默当作不限额）")
    void exhausted_fallsBackWhenScenarioMissing() {
        when(budgetStore.getTodayUsage("chat")).thenReturn(Optional.of(usage(299_000)));

        assertThat(guard(PropertyBindings.bind(AiProperties.class)).exhausted()).isTrue();
    }

    @Test
    @DisplayName("日限配 0 = 不限，任何用量都不判超限")
    void exhausted_zeroDailyLimitNeverExhausts() {
        var properties = PropertyBindings.bind(AiProperties.class, "budget.scenarios.chat.daily-token-limit", "0");
        when(budgetStore.getTodayUsage("chat")).thenReturn(Optional.of(usage(9_999_999)));

        assertThat(guard(properties).exhausted()).isFalse();
    }

    @Test
    @DisplayName("tryReserve 余量充足返回句柄，耗尽返回 null（流式入口与切面同一条原子预留协议）")
    void tryReserve_grantsOrDeniesAtomically() {
        when(budgetStore.tryReserve("chat", 1500, 300_000))
                .thenReturn(null)
                .thenReturn(TokenBudgetStorePort.TokenReservation.NOOP);

        var guard = guard(PropertyBindings.bind(AiProperties.class));

        assertThat(guard.tryReserve()).isNull();
        assertThat(guard.tryReserve()).isNotNull();
    }

    @Test
    @DisplayName("tryReserve 的预留量与判据同源：场景配置缺失用注解同值的兜底常量")
    void tryReserve_usesResolvedConfig() {
        var properties = PropertyBindings.bind(
                AiProperties.class,
                "budget.scenarios.chat.max-tokens-per-call",
                "800",
                "budget.scenarios.chat.daily-token-limit",
                "5000");
        when(budgetStore.tryReserve("chat", 800, 5000)).thenReturn(TokenBudgetStorePort.TokenReservation.NOOP);

        assertThat(guard(properties).tryReserve()).isNotNull();
    }

    @Test
    @DisplayName("带用户顺序留 -> 全局与用户限一起下发；拒绝时记 rejected 计数")
    void tryReserve_withUser_usesBothLimitsAndCountsRejection() {
        var properties = PropertyBindings.bind(
                AiProperties.class,
                "budget.scenarios.chat.max-tokens-per-call",
                "1500",
                "budget.scenarios.chat.daily-token-limit",
                "300000",
                "budget.scenarios.chat.daily-token-limit-per-user",
                "1000");
        when(budgetStore.tryReserve("chat", "user-1", 1500, 300_000, 1000))
                .thenReturn(TokenBudgetStorePort.TokenReservation.NOOP)
                .thenReturn(null);

        assertThat(guard(properties).tryReserve("user-1")).isNotNull();
        assertThat(guard(properties).tryReserve("user-1")).isNull();
        verify(budgetStore, org.mockito.Mockito.times(2)).tryReserve("chat", "user-1", 1500, 300_000, 1000);
        assertThat(meterRegistry
                        .counter("easyorange.ai.budget.rejected", "scenario", "chat")
                        .count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("budget.enabled=false 与切面同语义：不预检、不拒绝，也不碰存储")
    void disabledBudgetSkipsPrecheck() {
        var properties = PropertyBindings.bind(AiProperties.class, "budget.enabled", "false");
        var budget = guard(properties);

        assertThat(budget.tryReserve()).isNotNull();
        assertThat(budget.tryReserve("user-1")).isNotNull();
        assertThat(budget.exhausted()).isFalse();

        verifyNoInteractions(budgetStore);
    }

    @Test
    @DisplayName("评估跑批（machine）不占用户配额 —— 只走全局日限")
    void tryReserve_machineSubject_usesGlobalOnly() {
        var properties = PropertyBindings.bind(
                AiProperties.class,
                "budget.scenarios.chat.max-tokens-per-call",
                "1500",
                "budget.scenarios.chat.daily-token-limit",
                "300000",
                "budget.scenarios.chat.daily-token-limit-per-user",
                "1000");
        when(budgetStore.tryReserve("chat", 1500, 300_000)).thenReturn(TokenBudgetStorePort.TokenReservation.NOOP);

        assertThat(guard(properties).tryReserve(ChatToolLoop.MACHINE_SUBJECT)).isNotNull();

        verify(budgetStore).tryReserve("chat", 1500, 300_000);
    }

    private ChatTokenBudget guard(AiProperties properties) {
        return new ChatTokenBudget(new TokenBudgetGuard(budgetStore, properties, meterRegistry), properties);
    }

    private TokenBudgetStorePort.TokenUsage usage(int total) {
        return new TokenBudgetStorePort.TokenUsage(total, 0, 0, 0L);
    }
}
