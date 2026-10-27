package com.cartethyia.easyorange.ai.application.eval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 门禁自证 — 用生产 {@code eval/baselines.yaml} 的阈值反证「门禁真的会拦」。
 * <p>
 * 与 {@link GoldenSetEvaluatorTest} 的分工：那边用固定值测判定逻辑，这边绑定真实配置，防两类静默放松——
 * 阈值被改成 0 / 覆盖率下限归零时门禁恒真，以及阈值调松到评分值域之外后永远不可能失败。改基线必须让本类
 * 继续证明「存在一个失败输入」，否则门禁只是装饰。
 */
@DisplayName("EvalGate 自证（生产基线可失败性）")
class EvalGateSelfCheckTest {

    private final EvalBaselines baselines = new GoldenSetLoader().loadBaselines();

    @Test
    @DisplayName("阈值可失败性：每个下限都在值域内且大于 0，分数门槛高于最低分")
    void thresholdsAreFalsifiable() {
        EvalBaselines.Generation generation = baselines.generation();
        EvalBaselines.Retrieval retrieval = baselines.retrieval();
        EvalBaselines.Routing routing = baselines.routing();

        // Judge 分值是 1-5；门槛落到 1.0 及以下就没有任何分数能判失败
        assertThat(generation.scoreBaseline() - generation.scoreTolerance()).isGreaterThan(1.0);
        assertThat(generation.scoreTolerance()).isGreaterThanOrEqualTo(0.0);
        assertThat(generation.minCoverage()).isGreaterThan(0.0).isLessThanOrEqualTo(1.0);
        assertThat(retrieval.minHitAt5()).isGreaterThan(0.0).isLessThanOrEqualTo(1.0);
        assertThat(routing.minAccuracy()).isGreaterThan(0.0).isLessThanOrEqualTo(1.0);
        assertThat(routing.listingMinAccuracy()).isGreaterThan(0.0).isLessThanOrEqualTo(1.0);
    }

    @Test
    @DisplayName("分数门禁：基线通过、恰好等于基线-容忍度通过、再低一点即失败")
    void generationGate_failsBelowProductionFloor() {
        EvalBaselines.Generation generation = baselines.generation();
        double floor = generation.scoreBaseline() - generation.scoreTolerance();

        assertThat(EvalGate.check(
                                "chat",
                                generation.scoreBaseline(),
                                generation.scoreBaseline(),
                                generation.scoreTolerance())
                        .passed())
                .isTrue();
        assertThat(EvalGate.check("chat", floor, generation.scoreBaseline(), generation.scoreTolerance())
                        .passed())
                .isTrue();
        assertThat(EvalGate.check("chat", Math.nextDown(floor), generation.scoreBaseline(), generation.scoreTolerance())
                        .passed())
                .isFalse();
    }

    @Test
    @DisplayName("覆盖率门禁：刚好达到下限通过，低一个用例失败，分母为零也失败")
    void coverageGate_failsBelowProductionFloor() {
        double minCoverage = baselines.generation().minCoverage();
        int total = 10;
        int atFloor = (int) Math.ceil(minCoverage * total);

        assertThat(EvalGate.checkCoverage("chat", atFloor, total, minCoverage).passed())
                .isTrue();
        assertThat(EvalGate.checkCoverage("chat", atFloor - 1, total, minCoverage)
                        .passed())
                .isFalse();
        assertThat(EvalGate.checkCoverage("chat", 0, 0, minCoverage).passed()).isFalse();
    }

    @Test
    @DisplayName("检索门禁：hit@5 达到下限通过，低于下限失败")
    void retrievalGate_failsBelowProductionFloor() {
        double minHitAt5 = baselines.retrieval().minHitAt5();

        assertThat(EvalGate.check("retrieval", minHitAt5, minHitAt5, 0).passed())
                .isTrue();
        assertThat(EvalGate.check("retrieval", Math.nextDown(minHitAt5), minHitAt5, 0)
                        .passed())
                .isFalse();
    }

    @Test
    @DisplayName("路由门禁：chat / listing 各自达到下限通过，低于下限失败（容差为 0）")
    void routingGate_failsBelowProductionFloors() {
        EvalBaselines.Routing routing = baselines.routing();

        assertThat(EvalGate.check("routing", routing.minAccuracy(), routing.minAccuracy(), 0)
                        .passed())
                .isTrue();
        assertThat(EvalGate.check("routing", Math.nextDown(routing.minAccuracy()), routing.minAccuracy(), 0)
                        .passed())
                .isFalse();
        assertThat(EvalGate.check("listing-routing", routing.listingMinAccuracy(), routing.listingMinAccuracy(), 0)
                        .passed())
                .isTrue();
        assertThat(EvalGate.check(
                                "listing-routing",
                                Math.nextDown(routing.listingMinAccuracy()),
                                routing.listingMinAccuracy(),
                                0)
                        .passed())
                .isFalse();
    }
}
