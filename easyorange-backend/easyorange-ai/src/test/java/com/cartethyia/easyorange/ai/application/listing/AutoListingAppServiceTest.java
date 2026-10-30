package com.cartethyia.easyorange.ai.application.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cartethyia.easyorange.ai.application.dto.AutoListingResult;
import com.cartethyia.easyorange.ai.application.retrieval.KnowledgeRetrievalAppService;
import com.cartethyia.easyorange.ai.application.retrieval.ProductRetrievalAppService;
import com.cartethyia.easyorange.ai.application.support.ModelRouter;
import com.cartethyia.easyorange.ai.application.support.TokenBudgetGuard;
import com.cartethyia.easyorange.ai.application.toolcall.ToolCallDecider;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopKernel;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopOutcome;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.annotation.TokenBudget;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.model.ChatSource;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import com.cartethyia.easyorange.ai.domain.model.ToolCallStepView;
import com.cartethyia.easyorange.ai.domain.model.ToolLoopOutcomeView;
import com.cartethyia.easyorange.ai.domain.port.CategoryCatalogPort;
import com.cartethyia.easyorange.ai.domain.port.ChatStreamHandler;
import com.cartethyia.easyorange.ai.domain.port.MarketPriceStatsPort;
import com.cartethyia.easyorange.ai.domain.port.PromptRegistryPort;
import com.cartethyia.easyorange.ai.domain.port.TokenBudgetStorePort;
import com.cartethyia.easyorange.ai.domain.port.ToolCallStepTracePort;
import com.cartethyia.easyorange.ai.testsupport.PropertyBindings;
import com.cartethyia.easyorange.ai.testsupport.TestModelCaller;
import com.cartethyia.easyorange.ai.testsupport.TestPromptRegistry;
import com.cartethyia.easyorange.common.exception.BusinessException;
import com.cartethyia.easyorange.common.idgen.IdGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.ObjectMapper;

/**
 * 发布助手全链路测试 — 视觉预识别 → 工具循环 → 生成，模型全部走桩（真内核 + 真 ModelCaller +
 * 桩 ChatModel），覆盖步骤事件、降级口径与取图失败语义。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AutoListingAppService 测试（多步链路）")
class AutoListingAppServiceTest {

    private static final String CLUE_JSON = """
            {"itemName":"索尼 A7M3 微单","categoryGuess":"相机","conditionHint":"外观九成新","visibleDetails":["单机身","原厂背带"]}
            """;

    private static final String VALID_LISTING_JSON = """
            {"title":"索尼 A7M3 微单","description":"九成新单机身","price":8500,
            "categoryName":"手机数码","conditionLevel":"2","location":"上海",
            "complianceStatus":"ALLOWED","complianceReason":""}
            """;

    @Mock
    private ModelRouter modelRouter;

    @Mock
    private CategoryCatalogPort categoryCatalogPort;

    @Mock
    private VisionImageLoader visionImageLoader;

    private final ChatModel visionChatModel = mock(ChatModel.class);
    private final ChatModel decisionChatModel = mock(ChatModel.class);
    private final ChatModel textChatModel = mock(ChatModel.class);
    private final KnowledgeRetrievalAppService knowledgeRetrievalService = mock(KnowledgeRetrievalAppService.class);
    private final ProductRetrievalAppService productRetrievalService = mock(ProductRetrievalAppService.class);
    private final MarketPriceStatsPort priceStatsPort = mock(MarketPriceStatsPort.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final ArrayDeque<String> visionResponses = new ArrayDeque<>();
    private final ArrayDeque<ChatResponse> decisionResponses = new ArrayDeque<>();

    private AutoListingAppService service;

    @BeforeEach
    void setUp() {
        lenient().when(modelRouter.chooseForRole(ModelRouter.ROLE_VISION)).thenReturn(visionChatModel);
        lenient().when(modelRouter.chooseForRole(ModelRouter.ROLE_DECISION)).thenReturn(decisionChatModel);
        lenient().when(modelRouter.chooseForRole(ModelRouter.ROLE_TEXT)).thenReturn(textChatModel);
        lenient().when(categoryCatalogPort.listAvailableCategoryNames()).thenReturn(List.of("手机数码", "图书教材"));
        lenient()
                .when(visionChatModel.call(any(Prompt.class)))
                .thenAnswer(inv -> textResponse(visionResponses.pollFirst()));
        lenient().when(decisionChatModel.call(any(Prompt.class))).thenAnswer(inv -> {
            ChatResponse next = decisionResponses.pollFirst();
            return next != null ? next : textResponse("(无工具调用)");
        });
        // 取图转 data URL 是 I/O 边界，单测直通透传（取图行为由 VisionImageLoaderTest 覆盖）
        lenient().when(visionImageLoader.toDataUrls(any())).thenAnswer(inv -> inv.getArgument(0));

        service = newService(new TestPromptRegistry());
    }

    private AutoListingAppService newService(PromptRegistryPort promptRegistry) {
        return new AutoListingAppService(
                promptRegistry,
                TestModelCaller.create(modelRouter),
                categoryCatalogPort,
                visionImageLoader,
                new ToolLoopKernel(mock(ToolCallStepTracePort.class), stubIdGenerator(), ObservationRegistry.NOOP),
                new ListingToolsFactory(
                        knowledgeRetrievalService, productRetrievalService, categoryCatalogPort, priceStatsPort),
                new ToolCallDecider(TestModelCaller.create(modelRouter), new ObjectMapper()),
                new TokenBudgetGuard(
                        mock(TokenBudgetStorePort.class),
                        PropertyBindings.bind(AiProperties.class),
                        new SimpleMeterRegistry()),
                PropertyBindings.bind(AiProperties.class),
                new ListingLoopMetrics(meterRegistry));
    }

    /** 注解直接引用兜底常量；这里仍反射断言，防有人改回字面量后两条路径再次分叉。 */
    @Test
    @DisplayName("入口注解 == @TokenBudget(scenario=auto_listing)，上限与循环中途判定同源")
    void entryAnnotationMatchesLoopBudgetContract() throws NoSuchMethodException {
        TokenBudget limits = AutoListingAppService.class
                .getDeclaredMethod("generateListing", List.class, String.class, String.class, ChatStreamHandler.class)
                .getAnnotation(TokenBudget.class);

        assertThat(limits).isNotNull();
        assertThat(limits.scenario()).isEqualTo(ModelCallScope.AUTO_LISTING.budgetScenario());
        assertThat(AutoListingAppService.ANNOTATION_MAX_TOKENS_PER_CALL).isEqualTo(limits.maxTokensPerCall());
        assertThat(AutoListingAppService.ANNOTATION_DAILY_TOKEN_LIMIT).isEqualTo(limits.dailyTokenLimit());
    }

    private static IdGenerator stubIdGenerator() {
        IdGenerator generator = mock(IdGenerator.class);
        lenient().when(generator.generateId()).thenReturn("trace-1");
        return generator;
    }

    private static ChatResponse textResponse(@Nullable String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    /** 多模态请求的图片张数 —— messages[1] 是携带 media 的用户消息。 */
    private static int mediaCount(Prompt prompt) {
        return ((UserMessage) prompt.getInstructions().get(1)).getMedia().size();
    }

    /** 决策桩 — 依次返回模型要调的工具（入参格式「工具名:arguments JSON」），耗尽后回纯文本（决策失败降级）。 */
    private void stubDecisions(String... toolCalls) {
        for (String call : toolCalls) {
            String[] parts = call.split(":", 2);
            decisionResponses.add(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                    .content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", parts[0], parts[1])))
                    .build()))));
        }
    }

    private void enqueueVision(String... jsons) {
        visionResponses.addAll(List.of(jsons));
    }

    @Nested
    @DisplayName("generateListing 全链路")
    class FullFlowTests {

        @Test
        @DisplayName("预识别 → 决策 → 生成：字段落表，视觉模型至少两次（线索 + 生成）")
        void fullFlow() {
            enqueueVision(CLUE_JSON, VALID_LISTING_JSON);
            stubDecisions("finish:{\"thought\":\"信息已足够\"}");
            var steps = new RecordingHandler();

            AutoListingResult result =
                    service.generateListing(List.of("http://example.com/a.jpg"), null, "user-1", steps);

            assertThat(result.title()).isEqualTo("索尼 A7M3 微单");
            assertThat(result.price()).isEqualByComparingTo(new BigDecimal("8500"));
            assertThat(result.categoryName()).isEqualTo("手机数码");
            assertThat(result.complianceStatus()).isEqualTo("ALLOWED");
            assertThat(result.imageUsed()).isTrue();
            assertThat(steps.tools).containsExactly("finish");
            verify(visionChatModel, atLeast(2)).call(any(Prompt.class));
        }

        @Test
        @DisplayName("线索识别只喂前 clue-max-images 张图，最终生成仍用全部原图")
        void clueRecognition_usesCappedImages() {
            enqueueVision(CLUE_JSON, VALID_LISTING_JSON);
            stubDecisions("finish:{\"thought\":\"信息已足够\"}");
            List<String> images = List.of(
                    "http://example.com/1.jpg",
                    "http://example.com/2.jpg",
                    "http://example.com/3.jpg",
                    "http://example.com/4.jpg",
                    "http://example.com/5.jpg");

            service.generateListing(images, null, null, null);

            var prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(visionChatModel, times(2)).call(prompts.capture());
            assertThat(mediaCount(prompts.getAllValues().get(0))).isEqualTo(3);
            assertThat(mediaCount(prompts.getAllValues().get(1))).isEqualTo(5);
        }

        @Test
        @DisplayName("卖家备注同时进决策首轮与最终生成")
        void sellerNote_reachesDecisionAndGeneration() {
            enqueueVision(CLUE_JSON, VALID_LISTING_JSON);
            stubDecisions("finish:{\"thought\":\"信息已足够\"}");

            service.generateListing(List.of("http://example.com/a.jpg"), "快门两万次，原厂背带", "user-1", null);

            var prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(decisionChatModel).call(prompts.capture());
            assertThat(prompts.getValue().getInstructions().getLast().getText())
                    .contains("<seller_note>")
                    .contains("快门两万次");

            var visionPrompts = ArgumentCaptor.forClass(Prompt.class);
            verify(visionChatModel, atLeast(2)).call(visionPrompts.capture());
            assertThat(visionPrompts
                            .getAllValues()
                            .getLast()
                            .getInstructions()
                            .getLast()
                            .getText())
                    .contains("<seller_note>")
                    .contains("快门两万次");
        }

        @Test
        @DisplayName("线索识别失败但有卖家备注 -> 降级为纯文本链路继续生成")
        void clueFailure_withSellerNote_degrades() {
            enqueueVision("not json", VALID_LISTING_JSON);
            stubDecisions("finish:{\"thought\":\"备注已足够\"}");

            AutoListingResult result =
                    service.generateListing(List.of("http://example.com/a.jpg"), "索尼 A7M3，九成新", "user-1", null);

            assertThat(result.title()).isEqualTo("索尼 A7M3 微单");
            verify(visionChatModel, atLeast(2)).call(any(Prompt.class));
        }

        @Test
        @DisplayName("建议价超出召回行情 0.5x-2x 区间 -> 置 null，不让数量级幻觉落表")
        void outOfBandPrice_sanitizedToNull() {
            enqueueVision(CLUE_JSON, VALID_LISTING_JSON.replace("8500", "999999"));
            when(productRetrievalService.search(anyString(), anyInt()))
                    .thenReturn(List.of(
                            new ProductHit("p-1", "索尼 A7M3", BigDecimal.valueOf(8000), "手机数码", "九五新", 0.9),
                            new ProductHit("p-2", "索尼 A7M3 套机", BigDecimal.valueOf(9000), "手机数码", "九五新", 0.8)));
            stubDecisions(
                    "product_search:{\"thought\":\"召回同类\",\"query\":\"索尼 A7M3\"}", "finish:{\"thought\":\"行情已足够\"}");

            AutoListingResult result = service.generateListing(List.of("http://example.com/a.jpg"), null, null, null);

            assertThat(result.price()).isNull();
        }

        @Test
        @DisplayName("类目聚合行情进生成 prompt 并参与价格兜底（不依赖召回）")
        void aggregateStats_driveGenerationAndClamp() {
            enqueueVision(CLUE_JSON, VALID_LISTING_JSON.replace("8500", "999999"));
            when(priceStatsPort.stats("手机数码"))
                    .thenReturn(Optional.of(PriceStats.fromAggregate(
                                    20, new BigDecimal("7000"), new BigDecimal("12000"), new BigDecimal("9500"))
                            .orElseThrow()));
            stubDecisions(
                    "market_price_stats:{\"thought\":\"看行情\",\"categoryName\":\"手机数码\"}",
                    "finish:{\"thought\":\"行情已足够\"}");

            AutoListingResult result = service.generateListing(List.of("http://example.com/a.jpg"), null, null, null);

            assertThat(result.price()).isNull();
            var prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(visionChatModel, atLeast(2)).call(prompts.capture());
            assertThat(prompts.getAllValues()
                            .getLast()
                            .getInstructions()
                            .getLast()
                            .getText())
                    .contains("当前 20 件在售，均价 ¥9500");
        }

        @Test
        @DisplayName("合规状态越界 -> 收敛成 UNKNOWN，不把自造词透给前端")
        void unknownCompliance_normalized() {
            enqueueVision(CLUE_JSON, """
                    {"title":"索尼 A7M3 微单","description":"九成新","price":null,
                    "categoryName":"手机数码","conditionLevel":"2","location":"",
                    "complianceStatus":"MAYBE","complianceReason":""}
                    """);
            stubDecisions("finish:{\"thought\":\"信息已足够\"}");

            AutoListingResult result = service.generateListing(List.of("http://example.com/a.jpg"), null, null, null);

            assertThat(result.complianceStatus()).isEqualTo("UNKNOWN");
            assertThat(result.complianceReason()).isEqualTo("未获得明确的合规结论");
        }

        @Test
        @DisplayName("产出缺口落指标：无行情证据 + UNKNOWN 合规 -> price.missing{no_evidence} 与 compliance{unknown}")
        void gapMetrics_recordedOnGeneration() {
            enqueueVision(CLUE_JSON, """
                    {"title":"索尼 A7M3 微单","description":"九成新","price":null,
                    "categoryName":"手机数码","conditionLevel":"2","location":"",
                    "complianceStatus":"UNKNOWN","complianceReason":""}
                    """);
            stubDecisions("finish:{\"thought\":\"信息已足够\"}");

            service.generateListing(List.of("http://example.com/a.jpg"), null, null, null);

            assertThat(meterRegistry.counter("easyorange.ai.listing.generation").count())
                    .isEqualTo(1);
            assertThat(meterRegistry
                            .counter("easyorange.ai.listing.price.missing", "reason", "no_evidence")
                            .count())
                    .isEqualTo(1);
            assertThat(meterRegistry
                            .counter("easyorange.ai.listing.compliance", "status", "unknown")
                            .count())
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("模型漏了 categoryName -> 净化置空，不因不可变集合 contains(null) 炸掉整单")
        void missingCategoryName_sanitizedToNull() {
            enqueueVision(CLUE_JSON, """
                    {"title":"索尼 A7M3 微单","description":"九成新","price":null,
                    "categoryName":null,"conditionLevel":"2","location":"",
                    "complianceStatus":"ALLOWED","complianceReason":""}
                    """);
            stubDecisions("finish:{\"thought\":\"信息已足够\"}");

            AutoListingResult result = service.generateListing(List.of("http://example.com/a.jpg"), null, null, null);

            assertThat(result.categoryName()).isNull();
        }

        @Test
        @DisplayName("线索识别失败（模型返回不可解析）-> 抛 B8002，不进循环也不生成")
        void clueFailure_failsFast() {
            enqueueVision("not json");

            assertThatThrownBy(() -> service.generateListing(List.of("http://example.com/a.jpg"), null, null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo("B8002");
            verify(decisionChatModel, never()).call(any(Prompt.class));
        }

        @Test
        @DisplayName("取图失败 -> 降级为 B8002，不把坏图发给供应商")
        void imageLoadFailure_failsFast() {
            when(visionImageLoader.toDataUrls(any())).thenThrow(new IllegalStateException("图片下载失败: HTTP 404"));

            assertThatThrownBy(() -> service.generateListing(List.of("http://example.com/gone.jpg"), null, null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo("B8002");
        }

        @Test
        @DisplayName("生成失败（空输出）-> 抛 B8002")
        void generateFailure_failsExplicitly() {
            enqueueVision(CLUE_JSON, "");
            stubDecisions("finish:{\"thought\":\"直接收敛\"}");

            assertThatThrownBy(() -> service.generateListing(List.of("http://example.com/a.jpg"), null, null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo("B8002");
        }

        @Test
        @DisplayName("视觉生成失败但有线索 -> 换文本模型带 <image_clues> 再生成一次，标记 imageUsed=false")
        void visionGenerationFailure_degradesToTextWithClues() {
            enqueueVision(CLUE_JSON, "");
            when(textChatModel.call(any(Prompt.class))).thenReturn(textResponse(VALID_LISTING_JSON));
            stubDecisions("finish:{\"thought\":\"直接收敛\"}");

            AutoListingResult result = service.generateListing(List.of("http://example.com/a.jpg"), null, null, null);

            assertThat(result.title()).isEqualTo("索尼 A7M3 微单");
            assertThat(result.imageUsed()).isFalse();
            var prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(textChatModel).call(prompts.capture());
            assertThat(prompts.getValue().getInstructions().getLast().getText()).contains("<image_clues>");
        }

        @Test
        @DisplayName("决策失败（模型不回工具调用）-> 循环降级不报错，空观察照常进生成")
        void decisionFailed_degradesToGeneration() {
            enqueueVision(CLUE_JSON, VALID_LISTING_JSON);
            decisionResponses.add(textResponse("我觉得不用查"));

            AutoListingResult result = service.generateListing(List.of("http://example.com/a.jpg"), null, null, null);

            // 降级链路照常产出表单：行情缺失由生成器按 prompt 约束置 price = null，这里验证链路不死
            assertThat(result.title()).isEqualTo("索尼 A7M3 微单");
            assertThat(result.categoryName()).isEqualTo("手机数码");
        }

        @Test
        @DisplayName("Prompt 模板缺失时抛 IllegalStateException（配置错误 fail-fast，不伪装成 AI 不可用）")
        void missingPrompt_failsFast() {
            enqueueVision(CLUE_JSON);
            service = newService(TestPromptRegistry.empty());

            assertThatThrownBy(() -> service.generateListing(List.of("http://example.com/a.jpg"), null, null, null))
                    .isInstanceOf(IllegalStateException.class);
            verify(visionChatModel, never()).call(any(Prompt.class));
        }
    }

    @Nested
    @DisplayName("runToolLoop（评估入口，只跑循环）")
    class LoopOnlyTests {

        @Test
        @DisplayName("卖家线索文本进首轮上下文：禁售 → finish 两步收敛，toolPath 完整")
        void loopWithoutImages_usesSellerNote() {
            stubDecisions(
                    "knowledge_search:{\"thought\":\"查禁售\",\"query\":\"相机 禁售\"}", "finish:{\"thought\":\"禁售不再定价\"}");

            ListingLoopResult result = service.runToolLoop(null, "佳能单反相机 九成新 想出掉", "eval-listing-001", null, null);

            assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.FINISHED);
            assertThat(result.toolPath()).containsExactly("knowledge_search", "finish");
            assertThat(result.rounds()).isEqualTo(2);
        }

        @Test
        @DisplayName("机器归属（评估跑批传 null userId）-> 循环照常跑，toolPath 只含真实工具")
        void loopRunsForMachineSubject() {
            stubDecisions("finish:{\"thought\":\"线索已足够\"}");

            ListingLoopResult result = service.runToolLoop(null, "拍了几张耳机", null, null, null);

            assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.FINISHED);
            assertThat(result.toolPath()).containsExactly("finish");
        }
    }

    /** 记录 step 事件的回调桩。 */
    private static final class RecordingHandler implements ChatStreamHandler {

        private final List<String> tools = new ArrayList<>();

        @Override
        public void onStep(ToolCallStepView step) {
            tools.add(step.tool());
        }

        @Override
        public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

        @Override
        public void onToken(String token) {}

        @Override
        public void onSources(List<ChatSource> sources) {}

        @Override
        public void onDone(String fullAnswer) {}

        @Override
        public void onError(String message) {}
    }
}
