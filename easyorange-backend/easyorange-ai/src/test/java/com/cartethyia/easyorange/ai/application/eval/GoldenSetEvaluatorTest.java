package com.cartethyia.easyorange.ai.application.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cartethyia.easyorange.ai.application.chat.ChatAppService;
import com.cartethyia.easyorange.ai.application.chat.ChatToolLoop;
import com.cartethyia.easyorange.ai.application.chat.ChatTools;
import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.listing.AutoListingAppService;
import com.cartethyia.easyorange.ai.application.listing.ListingLoopResult;
import com.cartethyia.easyorange.ai.application.retrieval.KnowledgeRetrievalAppService;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopOutcome;
import com.cartethyia.easyorange.ai.domain.model.ArmComparisonReport;
import com.cartethyia.easyorange.ai.domain.model.GenerationReport;
import com.cartethyia.easyorange.ai.domain.model.GoldenSet;
import com.cartethyia.easyorange.ai.domain.model.GoldenSetCase;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.RetrievalReport;
import com.cartethyia.easyorange.ai.domain.model.RoutingReport;
import com.cartethyia.easyorange.ai.domain.port.RetrievalMetricPort;
import com.cartethyia.easyorange.common.idgen.IdGenerator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("GoldenSetEvaluator (金标准回归) -> 测试")
class GoldenSetEvaluatorTest {

    @Mock
    private GoldenSetLoader loader;

    @Mock
    private ChatAppService chatService;

    @Mock
    private Judge aiJudge;

    @Mock
    private KnowledgeRetrievalAppService retrievalService;

    @Mock
    private RetrievalMetricPort metricRecorder;

    @Mock
    private IdGenerator idGenerator;

    @Mock
    private ChatToolLoop toolCallLoop;

    @Mock
    private AutoListingAppService listingAppService;

    private GoldenSetEvaluator evaluator;

    private void setUp() {
        evaluator = new GoldenSetEvaluator(
                loader,
                chatService,
                aiJudge,
                retrievalService,
                metricRecorder,
                idGenerator,
                toolCallLoop,
                listingAppService);
    }

    /** 工具循环的桩结果 —— 路由评估只读 {@code toolPath}，召回物与结局对它无影响。 */
    private static ChatToolLoop.Result loopResult(String... tools) {
        List<String> path = List.of(tools);
        return new ChatToolLoop.Result(List.of(), List.of(), List.of(), ToolLoopOutcome.FINISHED, path.size(), path);
    }

    @Test
    @DisplayName("生成回归：逐条对照参考回答打分，聚合平均分")
    void evaluateGeneration_averages() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(
                        new GoldenSetCase("chat-001", "chat", "问题A", "参考A", List.of(), List.of()),
                        new GoldenSetCase("chat-002", "chat", "问题B", "参考B", List.of(), List.of()))));
        when(chatService.answer(any(ChatRequest.class), eq(ChatToolLoop.MACHINE_SUBJECT), isNull()))
                .thenReturn(new ChatAnswer("回答", List.of(), "eval-x", false));
        when(aiJudge.judgeAgainstReference("参考A", "回答")).thenReturn(Optional.of(new Judge.Judgement(4, "ok")));
        when(aiJudge.judgeAgainstReference("参考B", "回答")).thenReturn(Optional.of(new Judge.Judgement(3, "ok")));

        GenerationReport report = evaluator.evaluateGeneration();

        assertThat(report.totalCases()).isEqualTo(2);
        assertThat(report.judgedCases()).isEqualTo(2);
        assertThat(report.avgScore()).isEqualTo(3.5);
    }

    @Test
    @DisplayName("生成回归：模型异常跳过该条，不拖垮整批")
    void evaluateGeneration_skipsFailedCase() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(
                        List.of(new GoldenSetCase("chat-001", "chat", "问题A", null, List.of(), List.of()))));
        when(chatService.answer(any(ChatRequest.class), eq(ChatToolLoop.MACHINE_SUBJECT), isNull()))
                .thenThrow(new RuntimeException("model down"));

        GenerationReport report = evaluator.evaluateGeneration();

        assertThat(report.judgedCases()).isZero();
        assertThat(report.avgScore()).isZero();
    }

    @Test
    @DisplayName("多轮用例：两句共享一个新会话，只对最后一句的回答打分")
    void evaluateGeneration_multiTurnSharesSession() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(
                        new GoldenSetCase("chat-027", "chat", "问题A", "参考A", List.of(), List.of(), List.of("追问B")))));
        when(idGenerator.generateId()).thenReturn("run-1");
        when(chatService.answer(any(ChatRequest.class), eq(ChatToolLoop.MACHINE_SUBJECT), isNull()))
                .thenReturn(new ChatAnswer("第一轮回答", List.of(), "eval-run-1", false))
                .thenReturn(new ChatAnswer("第二轮回答", List.of(), "eval-run-1", false));
        when(aiJudge.judgeAgainstReference("参考A", "第二轮回答")).thenReturn(Optional.of(new Judge.Judgement(4, "ok")));

        GenerationReport report = evaluator.evaluateGeneration();

        assertThat(report.judgedCases()).isEqualTo(1);
        ArgumentCaptor<ChatRequest> requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatService, times(2)).answer(requests.capture(), eq(ChatToolLoop.MACHINE_SUBJECT), isNull());
        assertThat(requests.getAllValues()).extracting(ChatRequest::question).containsExactly("问题A", "追问B");
        // 两句必须落在同一个非空会话里，否则测不到「第二轮接不接得上第一轮」
        assertThat(requests.getAllValues().get(0).sessionId()).isNotBlank();
        assertThat(requests.getAllValues().get(1).sessionId())
                .isEqualTo(requests.getAllValues().get(0).sessionId());
    }

    @Test
    @DisplayName("RAG 双臂对照：逐条配对跑两臂，均值只算两臂都评上分的配对；评估请求不挂会话")
    void evaluateRagArmComparison_pairedDiffs() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(
                        List.of(new GoldenSetCase("chat-001", "chat", "问题A", "参考A", List.of(), List.of()))));
        // 有检索臂 = 全量工具面（null 白名单）；无检索臂 = 白名单只留 finish
        when(chatService.answer(any(ChatRequest.class), eq(ChatToolLoop.MACHINE_SUBJECT), isNull()))
                .thenReturn(new ChatAnswer("有检索回答", List.of(), null, false));
        when(chatService.answer(
                        any(ChatRequest.class),
                        eq(ChatToolLoop.MACHINE_SUBJECT),
                        argThat(allowed -> allowed != null && allowed.contains(ChatTools.TOOL_FINISH))))
                .thenReturn(new ChatAnswer("无检索回答", List.of(), null, false));
        when(aiJudge.judgeAgainstReference("参考A", "有检索回答")).thenReturn(Optional.of(new Judge.Judgement(5, "ok")));
        when(aiJudge.judgeAgainstReference("参考A", "无检索回答")).thenReturn(Optional.of(new Judge.Judgement(3, "ok")));

        ArmComparisonReport report = evaluator.evaluateRagArmComparison();

        assertThat(report.pairedCases()).isEqualTo(1);
        assertThat(report.retrievalMean()).isEqualTo(5.0);
        assertThat(report.noRetrievalMean()).isEqualTo(3.0);
        assertThat(report.meanDiff()).isEqualTo(2.0);
        assertThat(report.missingArms()).isEmpty();

        // 会话 id 必须为空：两臂挂同一 case 级会话键会串历史（无检索臂读到有检索臂刚落的那轮），配对差被稀释
        ArgumentCaptor<ChatRequest> requests = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatService, times(2)).answer(requests.capture(), eq(ChatToolLoop.MACHINE_SUBJECT), any());
        assertThat(requests.getAllValues())
                .allSatisfy(r -> assertThat(r.sessionId()).isNull());
    }

    @Test
    @DisplayName("检索回归：命中记 hit@5 + MRR 分量，逐条落库")
    void evaluateRetrieval_metrics() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(
                        new GoldenSetCase("retr-001", "retrieval", "退款", null, List.of("kb-0002"), List.of()),
                        new GoldenSetCase("retr-002", "retrieval", "禁售", null, List.of("kb-0005"), List.of()))));
        when(retrievalService.search("退款", 5)).thenReturn(List.of(new KnowledgeHit("kb-0002", "退款规则", "内容", 0.9)));
        when(retrievalService.search("禁售", 5)).thenReturn(List.of(new KnowledgeHit("kb-0001", "交易流程", "内容", 0.9)));
        when(idGenerator.generateId()).thenReturn("run-1");

        RetrievalReport report = evaluator.evaluateRetrieval();

        assertThat(report.totalCases()).isEqualTo(2);
        assertThat(report.hitCases()).isEqualTo(1);
        assertThat(report.hitRateAt5()).isEqualTo(0.5);
        assertThat(report.mrr()).isEqualTo(0.5);
        verify(metricRecorder).record("run-1", "retr-001", "退款", "kb-0002", true, 1.0);
        verify(metricRecorder).record("run-1", "retr-002", "禁售", "kb-0005", false, 0.0);
    }

    @Test
    @DisplayName("分流按 scope：chat 用例不进检索分母，retrieval 用例不进 Judge")
    void evaluate_scopesAreDisjoint() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(
                        new GoldenSetCase("chat-001", "chat", "问题A", "参考A", List.of("kb-0001"), List.of()),
                        new GoldenSetCase("retr-001", "retrieval", "退款", null, List.of("kb-0002"), List.of()))));
        when(chatService.answer(any(ChatRequest.class), eq(ChatToolLoop.MACHINE_SUBJECT), isNull()))
                .thenReturn(new ChatAnswer("回答", List.of(), "eval-x", false));
        when(aiJudge.judgeAgainstReference("参考A", "回答")).thenReturn(Optional.of(new Judge.Judgement(5, "ok")));
        when(retrievalService.search("退款", 5)).thenReturn(List.of(new KnowledgeHit("kb-0002", "退款规则", "内容", 1.0)));
        when(idGenerator.generateId()).thenReturn("run-1");

        GenerationReport generation = evaluator.evaluateGeneration();
        RetrievalReport retrieval = evaluator.evaluateRetrieval();

        // 带 gold_doc_ids 的 chat 用例只算生成、不算检索（分流按 scope，不按派生特征）
        assertThat(generation.totalCases()).isEqualTo(1);
        assertThat(retrieval.totalCases()).isEqualTo(1);
        assertThat(retrieval.hitRateAt5()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("路由回归：只跑标了 expected_tools 的 chat 用例，路径带上期望工具即命中")
    void evaluateRouting_countsMatches() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(
                        new GoldenSetCase(
                                "chat-001", "chat", "怎么退款", "参考", List.of(), List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH)),
                        new GoldenSetCase("chat-011", "chat", "在吗", "参考", List.of(), List.of(ChatTools.TOOL_FINISH)),
                        new GoldenSetCase("chat-016", "chat", "推荐什么数码", "参考", List.of(), List.of()))));
        when(toolCallLoop.run(any())).thenReturn(loopResult(ChatTools.TOOL_KNOWLEDGE_SEARCH, ChatTools.TOOL_FINISH));

        RoutingReport report = evaluator.evaluateRouting();

        // 前两条命中；chat-016 没标 expected_tools -> 不进分母（否则未标注等于判错）
        assertThat(report.totalCases()).isEqualTo(2);
        assertThat(report.correctCases()).isEqualTo(2);
        assertThat(report.accuracy()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("路由回归：走错工具（规则问题去查商品）算未命中，且仍计入分母")
    void evaluateRouting_countsRouteMiss() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(
                        new GoldenSetCase(
                                "chat-001", "chat", "怎么退款", "参考", List.of(), List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH)),
                        new GoldenSetCase("chat-011", "chat", "在吗", "参考", List.of(), List.of(ChatTools.TOOL_FINISH)))));
        when(toolCallLoop.run(any())).thenReturn(loopResult(ChatTools.TOOL_PRODUCT_SEARCH, ChatTools.TOOL_FINISH));

        RoutingReport report = evaluator.evaluateRouting();

        assertThat(report.totalCases()).isEqualTo(2);
        assertThat(report.correctCases()).isEqualTo(1);
        assertThat(report.accuracy()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("路由回归：循环跑挂按未命中算而不是剔除 —— 决策失败正是「没选出该选的工具」")
    void evaluateRouting_countsFailureAsMiss() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(new GoldenSetCase(
                        "chat-001", "chat", "怎么退款", "参考", List.of(), List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH)))));
        when(toolCallLoop.run(any())).thenThrow(new RuntimeException("decision down"));

        RoutingReport report = evaluator.evaluateRouting();

        assertThat(report.totalCases()).isEqualTo(1);
        assertThat(report.correctCases()).isZero();
        assertThat(report.accuracy()).isZero();
    }

    @Test
    @DisplayName("路由命中判据：只看期望工具在不在路径里，不比顺序与次数（多查一步不算走错）")
    void routeMatches_ignoresOrderAndCount() {
        assertThat(GoldenSetEvaluator.routeMatches(
                        List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH),
                        List.of(ChatTools.TOOL_PRODUCT_SEARCH, ChatTools.TOOL_KNOWLEDGE_SEARCH, ChatTools.TOOL_FINISH)))
                .isTrue();
        assertThat(GoldenSetEvaluator.routeMatches(List.of(ChatTools.TOOL_FINISH), List.of(ChatTools.TOOL_FINISH)))
                .isTrue();
        assertThat(GoldenSetEvaluator.routeMatches(
                        List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH), List.of(ChatTools.TOOL_FINISH)))
                .isFalse();
        // 决策失败降级由代码补检索，不进 toolPath —— 期望检索的用例据此判未命中
        assertThat(GoldenSetEvaluator.routeMatches(List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH), List.of()))
                .isFalse();
    }

    @Test
    @DisplayName("listing 路由回归：跑发布循环，全路径标注命中；轮数与路径逐条落日志")
    void evaluateListingRouting_countsMatches() {
        setUp();
        var fullPath = List.of(
                ChatTools.TOOL_KNOWLEDGE_SEARCH,
                ChatTools.TOOL_PRODUCT_SEARCH,
                ChatTools.TOOL_MARKET_PRICE_STATS,
                ChatTools.TOOL_FINISH);
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(
                        new GoldenSetCase("list-001", "listing", "索尼相机", null, List.of(), fullPath),
                        new GoldenSetCase(
                                "list-009",
                                "listing",
                                "飞天茅台",
                                null,
                                List.of(),
                                List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH, ChatTools.TOOL_FINISH)))));
        when(listingAppService.runToolLoop(isNull(), eq("索尼相机"), any(), isNull(), isNull()))
                .thenReturn(new ListingLoopResult(List.of(), List.of(), null, ToolLoopOutcome.FINISHED, 4, fullPath));
        when(listingAppService.runToolLoop(isNull(), eq("飞天茅台"), any(), isNull(), isNull()))
                .thenReturn(new ListingLoopResult(
                        List.of(),
                        List.of(),
                        null,
                        ToolLoopOutcome.FINISHED,
                        2,
                        List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH, ChatTools.TOOL_FINISH)));

        RoutingReport report = evaluator.evaluateListingRouting();

        assertThat(report.totalCases()).isEqualTo(2);
        assertThat(report.correctCases()).isEqualTo(2);
        assertThat(report.accuracy()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("listing 路由回归：禁售品类没查规则直接定价 -> 判未命中（禁售结论必须来自 knowledge_search）")
    void evaluateListingRouting_pricingWithoutRuleCheckIsMiss() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(new GoldenSetCase(
                        "list-009",
                        "listing",
                        "飞天茅台",
                        null,
                        List.of(),
                        List.of(ChatTools.TOOL_KNOWLEDGE_SEARCH, ChatTools.TOOL_FINISH)))));
        // 路由判据只看期望步骤是否发生（多查一步不算走错，那是 chat 链路定下的口径）；
        // 禁售品「不该定价」属生成侧约束，路由侧守住的是「查证动作必须发生」
        when(listingAppService.runToolLoop(isNull(), any(), any(), isNull(), isNull()))
                .thenReturn(new ListingLoopResult(
                        List.of(),
                        List.of(),
                        null,
                        ToolLoopOutcome.FINISHED,
                        3,
                        List.of(
                                ChatTools.TOOL_PRODUCT_SEARCH,
                                ChatTools.TOOL_MARKET_PRICE_STATS,
                                ChatTools.TOOL_FINISH)));

        RoutingReport report = evaluator.evaluateListingRouting();

        assertThat(report.correctCases()).isZero();
    }

    @Test
    @DisplayName("listing 路由回归：循环跑挂按未命中算而不是剔除")
    void evaluateListingRouting_failureIsMiss() {
        setUp();
        when(loader.load())
                .thenReturn(new GoldenSet(List.of(new GoldenSetCase(
                        "list-001", "listing", "q", null, List.of(), List.of(ChatTools.TOOL_FINISH)))));
        when(listingAppService.runToolLoop(isNull(), any(), any(), isNull(), isNull()))
                .thenThrow(new RuntimeException("decision down"));

        RoutingReport report = evaluator.evaluateListingRouting();

        assertThat(report.totalCases()).isEqualTo(1);
        assertThat(report.correctCases()).isZero();
    }

    @Test
    @DisplayName("MRR 分量：首个命中位置倒数，未命中为 0")
    void reciprocalRank() {
        assertThat(GoldenSetEvaluator.computeReciprocalRank(List.of("kb-1"), List.of("x", "kb-1")))
                .isEqualTo(0.5);
        assertThat(GoldenSetEvaluator.computeReciprocalRank(List.of("kb-1"), List.of("kb-1", "x")))
                .isEqualTo(1.0);
        assertThat(GoldenSetEvaluator.computeReciprocalRank(List.of("kb-1"), List.of("x", "y")))
                .isZero();
        assertThat(GoldenSetEvaluator.computeReciprocalRank(List.of("kb-1", "kb-2"), List.of("kb-2")))
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("EvalGate：分数低于基线 - 容忍度 -> 失败（卡 build），scope 由调用方传入")
    void evalGate() {
        assertThat(EvalGate.check("chat", 4.1, 4.0, 0.3).passed()).isTrue();
        assertThat(EvalGate.check("chat", 3.8, 4.0, 0.3).passed()).isTrue();
        assertThat(EvalGate.check("chat", 3.6, 4.0, 0.3).passed()).isFalse();
        assertThat(EvalGate.check("chat", 3.6, 4.0, 0.3).delta())
                .isCloseTo(-0.4, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(EvalGate.check("retrieval", 4.0, 4.0, 0.3).scope()).isEqualTo("retrieval");
    }

    @Test
    @DisplayName("EvalGate 覆盖率：评审大面积失败判失败（防「幸存者平均」蒙过分数门禁）")
    void evalGate_coverage() {
        // 阈值与生产同源（baselines.yaml 的 generation.min-coverage），此处按值传入以便覆盖边界
        double minCoverage = 0.8;
        // 30 条只评出 1 条、那 1 条拿了 5 分：均分漂亮但样本已不代表质量
        assertThat(EvalGate.checkCoverage("chat", 1, 30, minCoverage).passed()).isFalse();
        assertThat(EvalGate.checkCoverage("chat", 24, 30, minCoverage).passed()).isTrue();
        assertThat(EvalGate.checkCoverage("chat", 0, 0, minCoverage).passed()).isFalse();
    }
}
