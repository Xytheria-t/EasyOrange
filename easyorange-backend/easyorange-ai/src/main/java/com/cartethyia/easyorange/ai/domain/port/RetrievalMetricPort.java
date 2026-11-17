package com.cartethyia.easyorange.ai.domain.port;

/**
 * 检索指标端口 — 每条金标准检索用例落一行，按 runId 聚合出 hit@5 / MRR 趋势；实现方在
 * adapter/outbound（{@code eo_retrieval_metric} 表），记录失败只告警不抛出。
 */
public interface RetrievalMetricPort {

    /**
     * @param hitAt5 召回窗口（生产 topK=5）内是否命中任一 gold 文档 —— 与 {@code reciprocalRank} 同源但都落列：
     *               趋势查询要按它直接聚合，不必再在 SQL 里对 reciprocalRank 做条件判断
     */
    void record(String runId, String caseId, String query, String goldDocIds, boolean hitAt5, double reciprocalRank);
}
