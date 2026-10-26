package com.cartethyia.easyorange.ai.application.support;

import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.model.TokenBudgetPolicy;
import com.cartethyia.easyorange.ai.domain.port.TokenBudgetStorePort;
import com.cartethyia.easyorange.ai.domain.port.TokenBudgetStorePort.TokenReservation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * scenario 预算的解析与执行单点 —「yaml 配置优先、调用方兜底值其次」只在这里实现一次：切面前置检查、
 * chat 流式预留、chat / listing 循环中途判定全部经本类，杜绝多份同规则实现静默分叉（一处放行一处拒绝，
 * 症状只在超限当天出现）。兜底值由调用方传入：切面给注解、两条链路给各自与 {@code @TokenBudget} 反射
 * 契约锁死的常量；判定式收口在 {@link TokenBudgetPolicy}。
 */
@Component
@RequiredArgsConstructor
public class TokenBudgetGuard {

    private final TokenBudgetStorePort budgetStore;
    private final AiProperties aiProperties;
    private final MeterRegistry meterRegistry;

    /** 场景 → 使用率（0-100）；只在只读检查时刷新，不额外为指标读一次 Redis。 */
    private final Map<String, AtomicInteger> utilization = new ConcurrentHashMap<>();

    /** 解析场景预算 — 场景未配置时回退调用方兜底值；单独暴露是给切面按生效值写超限日志（与预留同一次解析）。 */
    public ResolvedBudget resolve(String scenario, int fallbackMaxPerCall, int fallbackDailyLimit) {
        var cfg = aiProperties.budget().resolve(scenario);
        return cfg != null
                ? new ResolvedBudget(cfg.maxTokensPerCall(), cfg.dailyTokenLimit(), cfg.dailyTokenLimitPerUser())
                : new ResolvedBudget(fallbackMaxPerCall, fallbackDailyLimit, 0);
    }

    /** 原子预留 — null 即场景日预算耗尽，转哪条降级由调用方定（切面抛异常 / 流式转 error 事件）。 */
    public @Nullable TokenReservation tryReserve(String scenario, ResolvedBudget budget) {
        return tryReserve(scenario, null, budget);
    }

    /**
     * 带用户归属的原子预留 — 全局日限与单用户日限同时判；{@code userId} 为空或用户限未配置时只判全局。
     * 拒绝时记 {@code easyorange.ai.budget.rejected{scenario}}，这是配额被触发的唯一统计面。
     */
    public @Nullable TokenReservation tryReserve(String scenario, @Nullable String userId, ResolvedBudget budget) {
        // 无用户归属 / 未配用户限时走全局旧签名：存储桩只关心全局维度，不必为同一语义实现两条路径
        var reservation = userId == null || budget.dailyTokenLimitPerUser() <= 0
                ? budgetStore.tryReserve(scenario, budget.maxTokensPerCall(), budget.dailyTokenLimit())
                : budgetStore.tryReserve(
                        scenario,
                        userId,
                        budget.maxTokensPerCall(),
                        budget.dailyTokenLimit(),
                        budget.dailyTokenLimitPerUser());
        if (reservation == null) {
            meterRegistry
                    .counter("easyorange.ai.budget.rejected", "scenario", scenario)
                    .increment();
        }
        return reservation;
    }

    /** 只读检查 — 用量含在途预留；{@code dailyTokenLimit <= 0} 表示不限，判据与切面预留同源。 */
    public boolean exhausted(String scenario, int fallbackMaxPerCall, int fallbackDailyLimit) {
        return exhausted(scenario, null, fallbackMaxPerCall, fallbackDailyLimit);
    }

    /** 只读检查（带用户）— 全局与用户两级都看；用户限未配置时等价于全局。 */
    public boolean exhausted(String scenario, @Nullable String userId, int fallbackMaxPerCall, int fallbackDailyLimit) {
        var budget = resolve(scenario, fallbackMaxPerCall, fallbackDailyLimit);
        int used = budgetStore
                .getTodayUsage(scenario)
                .map(TokenBudgetStorePort.TokenUsage::total)
                .orElse(0);
        updateUtilization(scenario, used, budget.dailyTokenLimit());
        if (TokenBudgetPolicy.exhausted(used, budget.maxTokensPerCall(), budget.dailyTokenLimit())) {
            return true;
        }
        if (userId == null || budget.dailyTokenLimitPerUser() <= 0) {
            return false;
        }
        int userUsed = budgetStore
                .getTodayUsage(scenario, userId)
                .map(TokenBudgetStorePort.TokenUsage::total)
                .orElse(0);
        return TokenBudgetPolicy.exhausted(userUsed, budget.maxTokensPerCall(), budget.dailyTokenLimitPerUser());
    }

    /** 生效预算 — 配置解析结果或调用方兜底值。 */
    public record ResolvedBudget(int maxTokensPerCall, int dailyTokenLimit, int dailyTokenLimitPerUser) {}

    private void updateUtilization(String scenario, int used, int limit) {
        if (limit <= 0) {
            return;
        }
        var percent = utilization.computeIfAbsent(
                scenario,
                key -> meterRegistry.gauge(
                        "easyorange.ai.budget.utilization",
                        List.of(Tag.of("scenario", key)),
                        new AtomicInteger(),
                        AtomicInteger::get));
        percent.set((int) Math.min(100, used * 100L / limit));
    }
}
