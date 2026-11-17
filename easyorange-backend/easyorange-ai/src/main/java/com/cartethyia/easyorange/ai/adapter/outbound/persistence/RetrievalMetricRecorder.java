package com.cartethyia.easyorange.ai.adapter.outbound.persistence;

import com.cartethyia.easyorange.ai.domain.port.RetrievalMetricPort;
import com.cartethyia.easyorange.common.idgen.IdGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 检索指标采样落库 — 每条金标准检索用例一行 eo_retrieval_metric，按 run_id 聚合即可产出 hit@5 / MRR 趋势
 * （AI dashboard 的 Judge 均分同源数据）。
 * <p>
 * 失败只告警不抛：调用方 {@code GoldenSetEvaluator} 在逐条用例的循环里调本方法，一条写失败抛出就会中断
 * 整轮回归、丢掉后面所有用例的采样。少一行趋势数据远好过没有这一轮数据。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalMetricRecorder implements RetrievalMetricPort {

    private static final String INSERT_SQL = """
            INSERT INTO eo_retrieval_metric (id, run_id, case_id, query_text, gold_doc_ids, hit_at_5, reciprocal_rank)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final IdGenerator idGenerator;

    @Override
    public void record(
            String runId, String caseId, String query, String goldDocIds, boolean hitAt5, double reciprocalRank) {
        try {
            jdbcTemplate.update(
                    INSERT_SQL,
                    idGenerator.generateId(),
                    runId,
                    caseId,
                    query,
                    goldDocIds,
                    hitAt5 ? 1 : 0,
                    reciprocalRank);
        } catch (Exception e) {
            log.warn("Record retrieval metric failed, skip", e);
        }
    }
}
