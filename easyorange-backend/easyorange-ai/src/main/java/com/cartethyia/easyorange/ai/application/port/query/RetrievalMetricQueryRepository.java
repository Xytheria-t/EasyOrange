package com.cartethyia.easyorange.ai.application.port.query;

import com.cartethyia.easyorange.ai.domain.enums.RetrievalEvalLine;
import com.cartethyia.easyorange.ai.domain.model.RetrievalEvalCaseMetric;
import com.cartethyia.easyorange.ai.domain.model.RetrievalEvalRun;
import com.cartethyia.easyorange.common.result.PageResult;
import java.util.List;

/**
 * 检索指标回看读仓储 — 读 {@code eo_retrieval_metric}（写侧见 {@code domain/port/RetrievalMetricPort}），
 * 兑现 ADR-0012「参数调整可基于历史数据回看」：调分块 / topK / RRF 的 k 后拿历史批次对比，不靠手感；
 * 批次口径在此声明（分母 = 该 run 用例数、按 case_id 前缀分评测线），实现侧只翻译成聚合 SQL。
 * <p>
 * 位置照 ADR-0006「Port 归调用方」：读模型是 application 层概念，落在 {@code application/port/query/}；
 * 实现是 composition 模块的 {@code JdbcRetrievalMetricQueryAdapter}（管理端只读统计走组合根装配）。
 */
public interface RetrievalMetricQueryRepository {

    /** 最近 {@code limit} 个批次，按采样时间倒序；同一 run 跨评测线时按前缀拆行。 */
    List<RetrievalEvalRun> recentRuns(RetrievalEvalLine line, int limit);

    /** 单个批次的用例级明细（分页），按命中与否升序 —— 未命中的排前面，回看时先看到问题用例。 */
    PageResult<RetrievalEvalCaseMetric> pageCases(String runId, int pageNum, int pageSize);
}
