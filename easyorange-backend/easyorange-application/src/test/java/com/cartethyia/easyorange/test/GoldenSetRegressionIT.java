package com.cartethyia.easyorange.test;

import static org.assertj.core.api.Assertions.assertThat;

import com.cartethyia.easyorange.ai.application.eval.EvalBaselines;
import com.cartethyia.easyorange.ai.application.eval.EvalGate;
import com.cartethyia.easyorange.ai.application.eval.GoldenSetEvaluator;
import com.cartethyia.easyorange.ai.application.eval.GoldenSetLoader;
import com.cartethyia.easyorange.ai.domain.model.GenerationReport;
import com.cartethyia.easyorange.ai.domain.model.RetrievalReport;
import com.cartethyia.easyorange.ai.domain.model.RoutingReport;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * 金标准集回归门禁（评估进 CI）— 跑真实 LLM 对 golden-set.yaml 全部用例
 * Judge 打分 + 检索指标 + 路由准确率，任一低于阈值即失败（卡 build）。
 * 阈值单一来源：{@code eval/baselines.yaml}（改阈值不用改本类）。
 * <p>
 * 需要真实 AI key：CI 的 ai-eval job（**按需 dispatch**，不做定时空跑——量级为百次真实模型调用）
 * 注入 EASYORANGE_AI_API_KEY 后经 failsafe 在 verify 阶段执行；本地/无 key 时自动跳过
 * （@EnabledIfEnvironmentVariable）。
 * <p>
 * <b>需要 ES</b>：retrieval 用例的 gold_doc_ids 按 ES 索引设计（dense_vector kNN + BM25 排名融合），
 * 种子文档以 status=PENDING 入库、由启动补索引（{@code KnowledgeBootstrapIndexer}）同步写入 ES。
 * 环境无 ES 时检索降级为 MySQL LIKE（只命中关键词字面重叠，召回质量差一个档次），
 * hit@5 必然明显下滑 —— 这是「测的是降级路径而非产品检索」的显式失败，不是抖动。
 * CI 由 ai-eval.yml 起 ES 并传 {@code -Deasyorange.search.elasticsearch.enabled=true}。
 */
@EnabledIfEnvironmentVariable(named = "EASYORANGE_AI_API_KEY", matches = ".+")
// 评估不碰语义缓存：读到上一次回答等于跳过被测改动，写回则白付向量化（evaluator 的 regenerate 只保证不读）
@TestPropertySource(properties = "easyorange.ai.semantic-cache.enabled=false")
class GoldenSetRegressionIT extends AbstractIntegrationTest {

    @Autowired
    private GoldenSetLoader loader;

    @Autowired
    private GoldenSetEvaluator evaluator;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 同一次 IT 的四条门禁共用一个批次，Grafana 按 run_id 可回看「这一轮到底过了没有」。 */
    private final String runId = UUID.randomUUID().toString();

    @Test
    void generationScoreAboveBaseline() {
        GenerationReport report = evaluator.evaluateGeneration();
        EvalBaselines.Generation thresholds = loader.loadBaselines().generation();

        // 覆盖率先行：评审大面积失败时均分是「幸存者平均」，不能拿它当质量结论
        EvalGate.GateResult coverage = EvalGate.checkCoverage(
                GoldenSetLoader.SCOPE_CHAT, report.judgedCases(), report.totalCases(), thresholds.minCoverage());
        assertGate(
                coverage,
                GoldenSetLoader.SCOPE_CHAT,
                "generation_coverage",
                report.judgedCases(),
                "chat 用例评审覆盖率 %.0f%%（%d/%d）低于下限 %.0f%%，均分不可信",
                coverage.actual() * 100,
                report.judgedCases(),
                report.totalCases(),
                coverage.baseline() * 100);

        EvalGate.GateResult score = EvalGate.check(
                GoldenSetLoader.SCOPE_CHAT, report.avgScore(), thresholds.scoreBaseline(), thresholds.scoreTolerance());
        assertGate(
                score,
                GoldenSetLoader.SCOPE_CHAT,
                "generation_score",
                report.judgedCases(),
                "chat 平均分 %.2f 低于基线 %.2f - %.2f（阈值见 eval/baselines.yaml），AI 质量发生回归",
                report.avgScore(),
                thresholds.scoreBaseline(),
                thresholds.scoreTolerance());
    }

    @Test
    void retrievalMetricsCollected() {
        double minHitAt5 = loader.loadBaselines().retrieval().minHitAt5();
        RetrievalReport report = evaluator.evaluateRetrieval();

        assertThat(report.totalCases()).as("金标准集检索用例应非空").isGreaterThan(0);
        assertGate(
                EvalGate.check(GoldenSetLoader.SCOPE_RETRIEVAL, report.hitRateAt5(), minHitAt5, 0),
                GoldenSetLoader.SCOPE_RETRIEVAL,
                "hit_at_5",
                report.totalCases(),
                "hit@5 低于下限 %.2f（阈值见 eval/baselines.yaml）：语料含同域干扰文档，命中不再是必然",
                minHitAt5);
    }

    @Test
    void routingAccuracyAboveFloor() {
        double minAccuracy = loader.loadBaselines().routing().minAccuracy();
        RoutingReport report = evaluator.evaluateRouting();

        assertThat(report.totalCases()).as("金标准集应存在标了 expected_tools 的 chat 用例").isGreaterThan(0);
        // 容差取 0 = 这是下限不是基线：路由错一步就直接答错，给容忍带等于把回归藏起来
        assertGate(
                EvalGate.check("routing", report.accuracy(), minAccuracy, 0),
                "routing",
                "routing_accuracy",
                report.totalCases(),
                "路由准确率 %.0f%%（%d/%d）低于下限 %.0f%%：模型选错工具这件事生成分门禁量不到",
                report.accuracy() * 100,
                report.correctCases(),
                report.totalCases(),
                minAccuracy * 100);
    }

    @Test
    void listingRoutingAccuracyAboveFloor() {
        double minAccuracy = loader.loadBaselines().routing().listingMinAccuracy();
        RoutingReport report = evaluator.evaluateListingRouting();

        assertThat(report.totalCases()).as("金标准集应存在 listing 路由用例").isGreaterThan(0);
        // 与 chat 路由同一条容差口径；阈值按多步链路单独标定（baselines.yaml 的 routing.listing-min-accuracy）
        assertGate(
                EvalGate.check("listing-routing", report.accuracy(), minAccuracy, 0),
                "listing-routing",
                "routing_accuracy",
                report.totalCases(),
                "发布链路路由准确率 %.0f%%（%d/%d）低于下限 %.0f%%：禁售查证 / 品类召回 / 行情统计的多步路径选错"
                        + "只有独立看工具路径才量得到（逐用例 outcome/rounds/toolPath 见运行日志）",
                report.accuracy() * 100,
                report.correctCases(),
                report.totalCases(),
                minAccuracy * 100);
    }

    /** 门禁判定 + 落库：先写后断言，红 run 的质量数字才留得下。scope 由调用方给 —— 覆盖率门禁的 scope
     * 自带 {@code -coverage} 后缀，落表仍按用例 scope 记，与 Grafana 面板的分组口径一致。 */
    private void assertGate(
            EvalGate.GateResult gate, String scope, String metric, int sampleSize, String failure, Object... args) {
        recordRun(scope, metric, gate.actual(), sampleSize, gate.baseline(), gate.passed());
        assertThat(gate.passed()).as(failure, args).isTrue();
    }

    /** 评测结果落库 —— Grafana「Judge 均分趋势」读这张表。 */
    private void recordRun(String scope, String metric, double value, int sampleSize, double baseline, boolean passed) {
        jdbcTemplate.update(
                """
                INSERT INTO eo_ai_eval_run (id, run_id, scope, metric, value, sample_size, baseline, passed)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID().toString(),
                runId,
                scope,
                metric,
                BigDecimal.valueOf(value),
                sampleSize,
                BigDecimal.valueOf(baseline),
                passed ? 1 : 0);
    }
}
