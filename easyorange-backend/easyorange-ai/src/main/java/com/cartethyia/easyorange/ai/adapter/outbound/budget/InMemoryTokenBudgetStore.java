package com.cartethyia.easyorange.ai.adapter.outbound.budget;

import com.cartethyia.easyorange.ai.domain.port.TokenBudgetStorePort;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

/**
 * 内存版 Token 预算存储 — 开发模式使用，重启后清空。
 * <p>
 * 预留与记账走 {@code AtomicReference} 的 CAS 重试循环，同 key 并发不丢增量 —— 只在单进程内成立：
 * <b>多副本部署必须切 {@code easyorange.ai.budget.store=redis}</b>，否则 N 个实例各记各的，日限被放大 N 倍。
 * key 为 {@code scenario + ":" + LocalDate.now()} 实现每日隔离，不做 TTL 清理（重启即清空）。
 * <p>
 * 用户维度 key 形如 {@code scenario:user:<id>:date}：全局与用户两桶分别 CAS，用户桶拒绝时回滚全局预留，
 * 不把一次失败请求算进全局在途占用。
 */
@Slf4j
public class InMemoryTokenBudgetStore implements TokenBudgetStorePort {

    private final Map<String, AtomicReference<TokenUsage>> store = new ConcurrentHashMap<>();

    public InMemoryTokenBudgetStore() {
        log.info("TokenBudgetStorePort: 使用内存版存储（开发模式，重启清空）——多副本部署须切 redis，否则日限被放大 N 倍");
    }

    @Override
    @Nullable
    public TokenReservation tryReserve(String scenario, int amount, int dailyLimit) {
        return reserveKey(todayKey(scenario), amount, dailyLimit);
    }

    @Override
    @Nullable
    public TokenReservation tryReserve(
            String scenario, @Nullable String userId, int amount, int dailyLimit, int perUserLimit) {
        if (userId == null || perUserLimit <= 0) {
            return tryReserve(scenario, amount, dailyLimit);
        }
        var global = reserveKey(todayKey(scenario), amount, dailyLimit);
        if (global == null) {
            return null;
        }
        var user = reserveKey(userKey(scenario, userId), amount, perUserLimit);
        if (user == null) {
            global.release();
            return null;
        }
        return () -> {
            user.release();
            global.release();
        };
    }

    @Override
    public Optional<TokenUsage> getTodayUsage(String scenario) {
        var ref = store.get(todayKey(scenario));
        return ref != null ? Optional.of(ref.get()) : Optional.empty();
    }

    @Override
    public Optional<TokenUsage> getTodayUsage(String scenario, @Nullable String userId) {
        if (userId == null) {
            return getTodayUsage(scenario);
        }
        var ref = store.get(userKey(scenario, userId));
        return ref != null ? Optional.of(ref.get()) : Optional.empty();
    }

    @Override
    public void recordUsage(String scenario, int inputTokens, int outputTokens) {
        recordKey(todayKey(scenario), inputTokens, outputTokens);
    }

    @Override
    public void recordUsage(String scenario, @Nullable String userId, int inputTokens, int outputTokens) {
        recordUsage(scenario, inputTokens, outputTokens);
        if (userId != null) {
            recordKey(userKey(scenario, userId), inputTokens, outputTokens);
        }
    }

    @Nullable
    private TokenReservation reserveKey(String key, int amount, int dailyLimit) {
        var ref = store.computeIfAbsent(
                key, k -> new AtomicReference<>(new TokenUsage(0, 0, 0, System.currentTimeMillis())));
        for (; ; ) {
            var current = ref.get();
            if (dailyLimit > 0 && current.total() + amount > dailyLimit) {
                return null;
            }
            var reserved = new TokenUsage(
                    current.inputTokens(),
                    current.outputTokens(),
                    current.reservedTokens() + amount,
                    System.currentTimeMillis());
            if (ref.compareAndSet(current, reserved)) {
                return () -> ref.updateAndGet(u -> new TokenUsage(
                        u.inputTokens(), u.outputTokens(), Math.max(0, u.reservedTokens() - amount), u.timestamp()));
            }
        }
    }

    private void recordKey(String key, int inputTokens, int outputTokens) {
        store.computeIfAbsent(key, k -> new AtomicReference<>(new TokenUsage(0, 0, 0, System.currentTimeMillis())))
                .updateAndGet(current -> new TokenUsage(
                        current.inputTokens() + inputTokens,
                        current.outputTokens() + outputTokens,
                        current.reservedTokens(),
                        System.currentTimeMillis()));
    }

    private String todayKey(String scenario) {
        return scenario + ":" + LocalDate.now();
    }

    private String userKey(String scenario, String userId) {
        return scenario + ":user:" + userId + ":" + LocalDate.now();
    }
}
