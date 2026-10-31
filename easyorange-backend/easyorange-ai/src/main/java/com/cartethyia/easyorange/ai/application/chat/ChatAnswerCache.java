package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.support.SemanticCacheMetrics;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.port.SemanticCachePort;
import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * 回答缓存 — 语义缓存（相似问题复用回答）与 stale 兜底（供应商故障复用旧回答）的统一入口。
 * <p>
 * 在链路里的位置：{@code ChatAppService} 每次问答先 {@link #probe}、成功后 {@link #store}、故障时
 * {@link #stale}。两个缓存都按用户分桶 —— 回答里注入了该用户的偏好与历史，跨桶命中即串号。
 * <p>
 * 一次探查同时返回查询向量与命中：向量只算一次，未命中时写回复用同一个向量；向量为空同时覆盖
 * forceFresh 绕过与 embedding 不可用 —— 查找与写入一起跳过，不会把不可用写成脏缓存。
 */
@Component
public class ChatAnswerCache {

    private final SemanticCachePort semanticCache;
    private final Cache<String, ChatAnswer> staleCache;

    /** forceFresh 绕过语义缓存的计数 — 绕过发生在调用缓存之前，缓存实现无从感知，只能由本类记。 */
    private final Counter bypassCounter;

    public ChatAnswerCache(
            SemanticCachePort semanticCache, Cache<String, ChatAnswer> staleCache, MeterRegistry meterRegistry) {
        this.semanticCache = semanticCache;
        this.staleCache = staleCache;
        this.bypassCounter = meterRegistry.counter(
                SemanticCacheMetrics.CACHE_METRIC, "outcome", SemanticCacheMetrics.Outcome.BYPASS.getTag());
    }

    /** 一次探查的结果：向量（空 = 本次不读不写语义缓存）与命中回答（可空）。 */
    record Probe(List<Float> queryEmbedding, @Nullable ChatAnswer hit) {

        boolean cacheable() {
            return !queryEmbedding.isEmpty();
        }
    }

    Probe probe(ChatRequest request, String userId) {
        if (request.forceFresh()) {
            bypassCounter.increment();
            return new Probe(List.of(), null);
        }
        List<Float> queryEmbedding = semanticCache.embedQuery(request.question());
        if (queryEmbedding.isEmpty()) {
            return new Probe(List.of(), null);
        }
        return new Probe(
                queryEmbedding,
                semanticCache
                        .lookUp(ModelCallScope.CHAT, userId, request.question(), queryEmbedding, ChatAnswer.class)
                        .orElse(null));
    }

    /** 成功回答双写：语义缓存（有向量才写）+ stale 兜底（无条件刷新 —— forceFresh 只绕语义缓存，故障时仍要拿得到旧回答）。 */
    void store(ChatRequest request, String userId, Probe probe, ChatAnswer answer) {
        if (probe.cacheable()) {
            semanticCache.store(ModelCallScope.CHAT, userId, request.question(), probe.queryEmbedding(), answer);
        }
        staleCache.put(staleKey(userId, request.question()), answer);
    }

    /** 供应商故障时的旧回答；没有返回 null，由调用方转统一降级文案。 */
    @Nullable
    ChatAnswer stale(String userId, String question) {
        return staleCache.getIfPresent(staleKey(userId, question));
    }

    /** stale 键 — 与语义缓存同一分桶口径（都按 userId），否则故障兜底会把一个人的旧回答返给另一个人。 */
    private static String staleKey(String userId, String question) {
        return ModelCallScope.CHAT.cacheKeyPrefix() + userId + ':' + question;
    }
}
