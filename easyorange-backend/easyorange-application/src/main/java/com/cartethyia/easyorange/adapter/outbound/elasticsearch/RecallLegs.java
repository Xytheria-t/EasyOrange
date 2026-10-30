package com.cartethyia.easyorange.adapter.outbound.elasticsearch;

import com.cartethyia.easyorange.ai.domain.model.RrfFusion;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;

/**
 * 单路召回的公共执行体 — 计时打点、收集有序 ID 与文档、失败降级为空路，三个 ES 适配器共用一份实现
 * （降级口径与指标语义各写一份迟早漂移）。
 * <p>
 * 单路异常在这里吞掉：只挂一路时另一路照常出结果；挂掉那一路的唯一可见面是 {@link SearchLegMetrics}
 * 的 failure 计数，故失败也要计时打点。
 */
@Slf4j
final class RecallLegs<T> {

    /** 单路召回结果：有序 ID、id → 文档（融合后按 id 回捞）、原始命中（失败路为 null，聚合不可用）。 */
    record Leg<T>(List<String> ids, Map<String, T> docs, SearchHits<T> hits) {

        /** 总命中数；失败路按 0 计，调用方不必再判 null。 */
        long total() {
            return hits == null ? 0L : hits.getTotalHits();
        }
    }

    private final ElasticsearchOperations operations;
    private final SearchLegMetrics metrics;
    private final SearchLegMetrics.Source source;
    private final Class<T> documentType;

    RecallLegs(
            ElasticsearchOperations operations,
            SearchLegMetrics metrics,
            SearchLegMetrics.Source source,
            Class<T> documentType) {
        this.operations = operations;
        this.metrics = metrics;
        this.source = source;
        this.documentType = documentType;
    }

    /** 两路召回 + RRF 融合的结果：融合排名（已截到 topK）+ 命中文档（按 id 回捞正文）。 */
    record Recall<T>(List<RrfFusion.Fused> ranked, Map<String, T> docs) {

        T doc(String id) {
            return docs.get(id);
        }
    }

    /** 跑两路召回并按 RRF 排名融合，取前 {@code topK} 条；某一路查询传 null 即跳过该路。 */
    Recall<T> recall(int topK, NativeQuery knnQuery, NativeQuery bm25Query) {
        var docsById = new LinkedHashMap<String, T>();
        var rankedLists = new ArrayList<List<String>>();
        if (knnQuery != null) {
            addLeg(SearchLegMetrics.Leg.KNN, knnQuery, docsById, rankedLists);
        }
        if (bm25Query != null) {
            addLeg(SearchLegMetrics.Leg.BM25, bm25Query, docsById, rankedLists);
        }
        var ranked = RrfFusion.fuse(RrfFusion.DEFAULT_K, rankedLists).stream()
                .limit(topK)
                .toList();
        return new Recall<>(ranked, docsById);
    }

    private void addLeg(
            SearchLegMetrics.Leg leg, NativeQuery query, Map<String, T> docsById, List<List<String>> rankedLists) {
        var result = run(leg, query);
        docsById.putAll(result.docs());
        if (!result.ids().isEmpty()) {
            rankedLists.add(result.ids());
        }
    }

    Leg<T> run(SearchLegMetrics.Leg leg, NativeQuery esQuery) {
        long start = System.nanoTime();
        try {
            var hits = operations.search(esQuery, documentType);
            var ids = new ArrayList<String>(hits.getSearchHits().size());
            var docs = new LinkedHashMap<String, T>();
            for (var hit : hits.getSearchHits()) {
                ids.add(hit.getId());
                docs.put(hit.getId(), hit.getContent());
            }
            metrics.record(source, leg, Duration.ofNanos(System.nanoTime() - start), true);
            return new Leg<>(ids, docs, hits);
        } catch (Exception e) {
            log.warn("Search recall leg failed, falling back to single-leg ranking, source={}, leg={}", source, leg, e);
            metrics.record(source, leg, Duration.ofNanos(System.nanoTime() - start), false);
            return new Leg<>(List.of(), Map.of(), null);
        }
    }
}
