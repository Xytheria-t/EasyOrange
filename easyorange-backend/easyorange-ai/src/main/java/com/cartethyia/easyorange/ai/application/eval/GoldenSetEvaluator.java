package com.cartethyia.easyorange.ai.application.eval;

import com.cartethyia.easyorange.ai.application.chat.ChatAppService;
import com.cartethyia.easyorange.ai.application.chat.ChatToolLoop;
import com.cartethyia.easyorange.ai.application.chat.ChatTools;
import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.listing.AutoListingAppService;
import com.cartethyia.easyorange.ai.application.listing.ListingLoopResult;
import com.cartethyia.easyorange.ai.application.retrieval.KnowledgeRetrievalAppService;
import com.cartethyia.easyorange.ai.application.support.RetrievalObservations;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopOutcome;
import com.cartethyia.easyorange.ai.domain.model.ArmComparisonReport;
import com.cartethyia.easyorange.ai.domain.model.GenerationReport;
import com.cartethyia.easyorange.ai.domain.model.GoldenSetCase;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.RetrievalReport;
import com.cartethyia.easyorange.ai.domain.model.RoutingReport;
import com.cartethyia.easyorange.ai.domain.port.RetrievalMetricPort;
import com.cartethyia.easyorange.common.idgen.IdGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * 金标准集回归评估器 — 三条评估线：生成质量（LLM-as-Judge）、检索质量（hit@5 / MRR）、路由质量
 * （期望工具路径命中率），外加按需跑的双臂对照（RAG 有效性）；三条线读同一份用例集、各按 scope 取子集。
 * <p>
 * 生成线对每个 chat 用例调 {@link ChatAppService#answer}（regenerate 跳过缓存查找；显式传机器主体
 * {@link ChatToolLoop#MACHINE_SUBJECT}；单轮传空会话不碰记忆，多轮每次评估新开独立会话）对照参考回答打分取均值；
 * 检索线逐条落 eo_retrieval_metric；路由线对标了 {@code expected_tools} 的用例跑一次工具循环。
 * <p>
 * <b>路由线只跑循环不跑生成</b>：它量的是选路，生成那步属生成分。两条线按 scope 字段分流，不用
 * 「有没有 gold_doc_ids」这类派生特征 —— 那会让带 gold 的生成用例同时进检索分母。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoldenSetEvaluator {

    /** 无检索臂的白名单：只留 finish —— 模型拿不到检索工具的 schema，凭自身知识作答。 */
    private static final Set<String> NO_RETRIEVAL_TOOLS = Set.of(ChatTools.TOOL_FINISH);

    private final GoldenSetLoader loader;
    private final ChatAppService chatService;
    private final Judge aiJudge;
    private final KnowledgeRetrievalAppService retrievalService;
    private final RetrievalMetricPort metricRecorder;
    private final IdGenerator idGenerator;
    private final ChatToolLoop toolCallLoop;
    private final AutoListingAppService listingAppService;

    private List<GoldenSetCase> casesOf(String scope) {
        return loader.load().cases().stream()
                .filter(c -> scope.equals(c.scope()))
                .toList();
    }

    /** 生成质量回归：全部 chat 用例 Judge 打分取均值。 */
    public GenerationReport evaluateGeneration() {
        var cases = casesOf(GoldenSetLoader.SCOPE_CHAT);
        int judged = 0;
        int scoreSum = 0;
        for (var c : cases) {
            Optional<Judge.Judgement> judgement = scoreCase(c, null);
            if (judgement.isPresent()) {
                judged++;
                scoreSum += judgement.get().score();
            }
        }
        // 均值分母是「成功评分数」而非 cases.size()：判分失败不进平均，其流失由 GenerationReport 的
        // judgedCases 对比 totalCases 暴露 —— 拿全量当分母会把「模型答不出」算成「模型答得差」。
        double avg = ratio(scoreSum, judged);
        log.info(
                "Golden set generation eval: judged {}/{} cases, avg score = {}",
                judged,
                cases.size(),
                "%.2f".formatted(avg));
        return new GenerationReport(cases.size(), judged, avg);
    }

    /**
     * RAG 有效性对照（双臂）— 同批 chat 用例跑两臂，唯一变量是检索来源：有检索臂走全量工具集，
     * 无检索臂只挂 finish（模型拿不到任何检索工具 schema）；同模型、同 Judge 提示词、同机器主体、
     * 同 regenerate，评分路径复用 {@link #scoreCase}，只报配对差分（{@link ArmComparisonReport}），
     * 两臂绝对分不作对外质量证据。
     */
    public ArmComparisonReport evaluateRagArmComparison() {
        var cases = casesOf(GoldenSetLoader.SCOPE_CHAT);
        var diffs = new ArrayList<Double>();
        var missing = new ArrayList<String>();
        double retrievalSum = 0;
        double noRetrievalSum = 0;
        for (var c : cases) {
            var retrieval = scoreCase(c, null);
            var noRetrieval = scoreCase(c, NO_RETRIEVAL_TOOLS);
            if (retrieval.isEmpty() || noRetrieval.isEmpty()) {
                missing.add(c.id() + "(有检索=" + retrieval.isPresent() + ",无检索=" + noRetrieval.isPresent() + ")");
                continue;
            }
            double r = retrieval.get().score();
            double n = noRetrieval.get().score();
            retrievalSum += r;
            noRetrievalSum += n;
            diffs.add(r - n);
        }
        double meanDiff =
                diffs.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        int paired = diffs.size();
        var report = new ArmComparisonReport(
                paired,
                ratio(retrievalSum, paired),
                ratio(noRetrievalSum, paired),
                meanDiff,
                stdDev(diffs),
                List.copyOf(missing));
        log.info(
                "RAG arm comparison (paired n={}): retrieval={} noRetrieval={} meanDiff={} stdDev={} missing={}",
                report.pairedCases(),
                "%.2f".formatted(report.retrievalMean()),
                "%.2f".formatted(report.noRetrievalMean()),
                "%+.4f".formatted(report.meanDiff()),
                "%.4f".formatted(report.diffStdDev()),
                report.missingArms());
        return report;
    }

    /**
     * 跑一臂并评分 — {@code allowedTools} 为 null 即全量工具集（与生产路径同一条流程）。单轮用例传 null
     * 会话：评估无状态，不读也不写记忆；多轮用例按 follow_ups 顺序在同一新会话里跑完、只对最后一句打分，
     * 会话 ID 每次调用重新生成 —— 两臂各跑各的，避免读到对方刚落的那轮（历史会同时进决策与生成 prompt）。
     */
    private Optional<Judge.Judgement> scoreCase(GoldenSetCase c, @Nullable Set<String> allowedTools) {
        try {
            String sessionId = c.followUps().isEmpty() ? null : "eval-" + idGenerator.generateId();
            List<String> turns = turnsOf(c);
            // 评的是用户最终看到的回答，所以走 answer() 全链路（准备 → 循环 → 生成），任一步坏了都落在分数上；
            // regenerate 置 true：命中语义缓存时评的是上一次的回答，等于跳过被测改动。写回侧另有评估 IT 关缓存
            // 兜底 —— 跑批答案落进机器桶没人读，但每次白付一次向量化调用
            ChatAnswer answer = chatService.answer(
                    new ChatRequest(turns.get(0), sessionId, true), ChatToolLoop.MACHINE_SUBJECT, allowedTools);
            for (int i = 1; i < turns.size(); i++) {
                answer = chatService.answer(
                        new ChatRequest(turns.get(i), sessionId, true), ChatToolLoop.MACHINE_SUBJECT, allowedTools);
            }
            // 只有对照参考回答这一条评分路径：chat 用例必带 reference_answer，加载期已强校验
            return aiJudge.judgeAgainstReference(c.referenceAnswer(), answer.answer());
        } catch (Exception e) {
            log.warn("golden case {} generation eval failed: {}", c.id(), e.getMessage());
            return Optional.empty();
        }
    }

    /** 用例的实际对话轮次：第一句 + 追问；单轮用例只有一句。 */
    private static List<String> turnsOf(GoldenSetCase c) {
        return Stream.concat(Stream.of(c.question()), c.followUps().stream()).toList();
    }

    /** 占比 / 均值 —— 空样本报 0 而不是 NaN：门禁要看到的是「没有样本」这一个信号。 */
    private static double ratio(double numerator, int denominator) {
        return denominator == 0 ? 0 : numerator / denominator;
    }

    /** 配对差分的样本标准差 — 判「差分是信号还是单轮噪声」的量级依据（n-1 分母）。 */
    private static double stdDev(List<Double> diffs) {
        if (diffs.size() < 2) {
            return 0;
        }
        double mean = diffs.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double variance =
                diffs.stream().mapToDouble(d -> (d - mean) * (d - mean)).sum() / (diffs.size() - 1);
        return Math.sqrt(variance);
    }

    /**
     * 检索质量回归：全部 retrieval 用例跑检索，算 hit@5 / MRR 并逐条落库。分母是全量 {@code cases.size()}，
     * 与生成分的「成功评分数」相反：检索是纯本地计算、没有「判分失败」这一态，漏掉的只能是真实未命中。
     */
    public RetrievalReport evaluateRetrieval() {
        var cases = casesOf(GoldenSetLoader.SCOPE_RETRIEVAL);
        String runId = idGenerator.generateId();
        int hits = 0;
        double mrrSum = 0;
        for (var c : cases) {
            // topK 取生产检索同一常量：hit@5 的 5 就是产品召回窗口，评估不另立一套
            List<KnowledgeHit> results = retrievalService.search(c.question(), RetrievalObservations.TOP_K);
            List<String> hitIds = results.stream().map(KnowledgeHit::docId).toList();
            double rr = computeReciprocalRank(c.goldDocIds(), hitIds);
            if (rr > 0) {
                hits++;
            }
            mrrSum += rr;
            metricRecorder.record(runId, c.id(), c.question(), String.join(",", c.goldDocIds()), rr > 0, rr);
        }
        double hitRate = ratio(hits, cases.size());
        double mrr = ratio(mrrSum, cases.size());
        log.info(
                "Golden set retrieval eval: hit {}/{} cases, hit@5 = {}, MRR = {}",
                hits,
                cases.size(),
                "%.2f%%".formatted(hitRate * 100),
                "%.4f".formatted(mrr));
        return new RetrievalReport(cases.size(), hits, hitRate, mrr);
    }

    /**
     * 跑失败 / 降级（{@code decision_failed}、{@code step_limit}）算未命中且仍计入分母 —— 决策失败正是
     * 「没选出该选的工具」的一种形态，排除掉等于把最该看的失败藏起来。只收 chat 用例：listing 多步用例走
     * {@link #evaluateListingRouting()}，两条流程难度不同型、阈值分开。
     */
    public RoutingReport evaluateRouting() {
        var cases = casesOf(GoldenSetLoader.SCOPE_CHAT).stream()
                .filter(c -> !c.expectedTools().isEmpty())
                .toList();
        int correct = 0;
        for (var c : cases) {
            List<String> actual;
            try {
                actual = toolCallLoop
                        .run(new ChatToolLoop.Input(
                                c.question(),
                                "eval-" + c.id(),
                                ChatToolLoop.MACHINE_SUBJECT,
                                List.of(),
                                List.of(),
                                null))
                        .toolPath();
            } catch (Exception e) {
                log.warn("golden case {} routing eval failed: {}", c.id(), e.getMessage());
                actual = List.of();
            }
            if (routeMatches(c.expectedTools(), actual)) {
                correct++;
            } else {
                log.info(
                        "golden case {} route miss: expected={}, actual={}",
                        c.id(),
                        String.join(",", c.expectedTools()),
                        actual.isEmpty() ? "(无)" : String.join(",", actual));
            }
        }
        double accuracy = ratio(correct, cases.size());
        log.info(
                "Golden set routing eval: hit {}/{} cases, accuracy = {}",
                correct,
                cases.size(),
                "%.2f%%".formatted(accuracy * 100));
        return new RoutingReport(cases.size(), correct, accuracy);
    }

    /**
     * 发布流程路由回归 — listing 用例跑发布工具循环（只跑循环不生成），判据与 chat 路由同一条。
     * 每条用例落一行 outcome / rounds / toolPath：多步流程「实际走几步、路径长什么样」是多步化有没有
     * 意义的硬证据；只打日志聚合，RoutingReport 保持三字段不因评估扩列。
     */
    public RoutingReport evaluateListingRouting() {
        var cases = casesOf(GoldenSetLoader.SCOPE_LISTING);
        int correct = 0;
        int roundsSum = 0;
        for (var c : cases) {
            List<String> actual;
            ToolLoopOutcome outcome;
            int rounds;
            try {
                ListingLoopResult result =
                        listingAppService.runToolLoop(null, c.question(), "eval-" + c.id(), null, null);
                actual = result.toolPath();
                outcome = result.outcome();
                rounds = result.rounds();
            } catch (Exception e) {
                log.warn("golden case {} listing routing eval failed: {}", c.id(), e.getMessage());
                actual = List.of();
                outcome = ToolLoopOutcome.ERROR;
                rounds = 0;
            }
            roundsSum += rounds;
            boolean hit = routeMatches(c.expectedTools(), actual);
            if (hit) {
                correct++;
            }
            log.info(
                    "golden case {} listing route: expected={}, actual={}, outcome={}, rounds={}",
                    c.id(),
                    String.join(",", c.expectedTools()),
                    actual.isEmpty() ? "(无)" : String.join(",", actual),
                    outcome.getTag(),
                    rounds);
        }
        double accuracy = ratio(correct, cases.size());
        double avgRounds = ratio(roundsSum, cases.size());
        log.info(
                "Golden set listing routing eval: hit {}/{} cases, accuracy = {}, avg rounds = {}",
                correct,
                cases.size(),
                "%.2f%%".formatted(accuracy * 100),
                "%.2f".formatted(avgRounds));
        return new RoutingReport(cases.size(), correct, accuracy);
    }

    /** 路由命中判据：期望工具都在实际路径里即可，不比顺序与次数 —— 模型为稳妥多查一步仍然拿到了该查的
     * 信息，按顺序判错会让指标惩罚正确行为。 */
    static boolean routeMatches(List<String> expectedTools, List<String> actualToolPath) {
        return expectedTools.stream().allMatch(actualToolPath::contains);
    }

    /** MRR 分量：第一个命中的期望文档在第 i 位（1 起）得 1/i，未命中为 0。 */
    static double computeReciprocalRank(List<String> goldDocIds, List<String> hitIds) {
        for (int i = 0; i < hitIds.size(); i++) {
            if (goldDocIds.contains(hitIds.get(i))) {
                return 1.0 / (i + 1);
            }
        }
        return 0;
    }
}
