package com.cartethyia.easyorange.ai.application.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.cartethyia.easyorange.ai.adapter.outbound.budget.InMemoryTokenBudgetStore;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.port.ModelCallLogPort;
import com.cartethyia.easyorange.ai.testsupport.PropertyBindings;
import com.cartethyia.easyorange.ai.testsupport.TestModelCaller;
import com.openai.core.JsonValue;
import com.openai.models.completions.CompletionUsage;
import java.util.List;
import java.util.Optional;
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
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

@ExtendWith(MockitoExtension.class)
@DisplayName("ModelCaller 调用去重工具测试")
class ModelCallerTest {

    @Mock
    private ChatModel chatModel;

    @Mock
    private EmbeddingModel embeddingModel;

    @Mock
    private ModelCallLogPort callLogRecorder;

    private ModelCaller modelCaller;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        modelCaller = TestModelCaller.create(callLogRecorder, TestModelCaller.routerReturning(chatModel));
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Nested
    @DisplayName("callText")
    class CallTextTests {

        @Test
        @DisplayName("system + user 双消息文本生成（委托多消息重载，消息形状不变）")
        void callText_success() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("你好"));

            String result = modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            assertThat(result).isEqualTo("你好");
            var captor = ArgumentCaptor.forClass(Prompt.class);
            verify(chatModel).call(captor.capture());
            assertThat(captor.getValue().getInstructions()).hasSize(2);
        }

        @Test
        @DisplayName("带 scope 调用 -> 成功时记录日志（scope/model/promptHash/耗时）")
        void callText_withScope_recordsLog() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("你好"));

            String result = modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            assertThat(result).isEqualTo("你好");
            verify(callLogRecorder)
                    .record(
                            eq("CHAT"),
                            anyString(),
                            anyString(),
                            eq("你好"),
                            anyLong(),
                            anyInt(),
                            anyInt(),
                            anyInt(),
                            eq(true),
                            isNull());
        }

        @Test
        @DisplayName("带 scope 调用失败 -> 记录失败日志后重抛异常")
        void callText_withScope_recordsFailure() {
            when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("API timeout"));

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user"))
                    .isInstanceOf(RuntimeException.class);

            verify(callLogRecorder)
                    .record(
                            eq("CHAT"),
                            anyString(),
                            anyString(),
                            isNull(),
                            anyLong(),
                            anyInt(),
                            anyInt(),
                            anyInt(),
                            eq(false),
                            anyString());
        }

        @Test
        @DisplayName("成功调用 -> 响应文本与 scope 落进调用日志")
        void callText_success_recordsCallLog() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("你好"));

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            verify(callLogRecorder)
                    .record(
                            eq("CHAT"),
                            anyString(),
                            anyString(),
                            eq("你好"),
                            anyLong(),
                            anyInt(),
                            anyInt(),
                            anyInt(),
                            eq(true),
                            isNull());
        }

        @Test
        @DisplayName("超长异常消息按 error_msg 列宽截断 —— 供应商异常体常含完整 HTTP 响应，不截断整条记录写不进去")
        void callText_truncatesOversizedErrorMessage() {
            when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("x".repeat(5000)));

            assertThatThrownBy(() -> modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user"))
                    .isInstanceOf(RuntimeException.class);

            var captor = ArgumentCaptor.forClass(String.class);
            verify(callLogRecorder)
                    .record(
                            eq("CHAT"),
                            anyString(),
                            anyString(),
                            isNull(),
                            anyLong(),
                            anyInt(),
                            anyInt(),
                            anyInt(),
                            eq(false),
                            captor.capture());
            assertThat(captor.getValue()).hasSize(512);
        }
    }

    @Nested
    @DisplayName("callJson")
    class CallJsonTests {

        @Test
        @DisplayName("JSON 结构化输出请求并返回文本")
        void callJson_success() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("{\"key\":\"value\"}"));

            String result = modelCaller.callJson(ModelRouter.ROLE_JUDGE, "system", "user");

            assertThat(result).isEqualTo("{\"key\":\"value\"}");
            verify(chatModel).call(any(Prompt.class));
        }
    }

    @Nested
    @DisplayName("embed")
    class EmbedTests {

        @Test
        @DisplayName("float[] 向量转 List<Float>（ES kNN 查询需要的形态）")
        void embed_convertsArray() {
            when(embeddingModel.embedForResponse(List.of("iPhone 14")))
                    .thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[] {1.0f, 2.5f, -3.0f}, 0))));

            List<Float> result = modelCaller.embed(embeddingModel, ModelCallScope.SEMANTIC, "iPhone 14");

            assertThat(result).containsExactly(1.0f, 2.5f, -3.0f);
        }

        @Test
        @DisplayName("批量向量化 -> 记账摘要随整批文本变化（同块数不同内容不能并成报表同一条）")
        void embedBatch_promptHashTracksContent() {
            when(embeddingModel.embedForResponse(anyList()))
                    .thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[] {1.0f}, 0))));

            modelCaller.embedBatch(embeddingModel, ModelCallScope.KNOWLEDGE, List.of("第一块", "第二块"));
            modelCaller.embedBatch(embeddingModel, ModelCallScope.KNOWLEDGE, List.of("第三块", "第四块"));

            var captor = ArgumentCaptor.forClass(String.class);
            verify(callLogRecorder, times(2))
                    .record(
                            eq("KNOWLEDGE"),
                            anyString(),
                            captor.capture(),
                            isNull(),
                            anyLong(),
                            anyInt(),
                            anyInt(),
                            anyInt(),
                            eq(true),
                            isNull());
            assertThat(captor.getAllValues()).doesNotHaveDuplicates();
        }
    }

    @Nested
    @DisplayName("callJsonWithImages")
    class CallJsonAsWithImagesTests {

        @Test
        @DisplayName("多图按 URL 后缀标注 MIME，随提示词交给视觉模型并解析成结构化结果")
        void callJsonWithImages_attachesMediaAndParses() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("{\"title\":\"二手相机\"}"));

            Optional<Listing> result = modelCaller.callJsonWithImages(
                    ModelRouter.ROLE_VISION,
                    ModelCallScope.AUTO_LISTING,
                    "system",
                    "user",
                    List.of("http://example.com/a.png", "http://example.com/b.webp"),
                    Listing.class);

            assertThat(result).isPresent();
            assertThat(result.get().title()).isEqualTo("二手相机");

            var captor = ArgumentCaptor.forClass(Prompt.class);
            verify(chatModel).call(captor.capture());
            var userMessage = (UserMessage) captor.getValue().getInstructions().get(1);
            assertThat(userMessage.getText()).isEqualTo("user");
            assertThat(userMessage.getMedia())
                    .extracting(Media::getMimeType)
                    .containsExactly(Media.Format.IMAGE_PNG, Media.Format.IMAGE_WEBP);
        }

        @Test
        @DisplayName("data URL 从 mime 头解析类型（服务端取图转 base64 后的内联形态，后缀推断对 base64 无效）")
        void callJsonWithImages_dataUrlMimeFromHeader() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("{\"title\":\"二手相机\"}"));

            Optional<Listing> result = modelCaller.callJsonWithImages(
                    ModelRouter.ROLE_VISION,
                    ModelCallScope.AUTO_LISTING,
                    "system",
                    "user",
                    List.of("data:image/png;base64,iVBORw0KGgo="),
                    Listing.class);

            assertThat(result).isPresent();

            var captor = ArgumentCaptor.forClass(Prompt.class);
            verify(chatModel).call(captor.capture());
            var userMessage = (UserMessage) captor.getValue().getInstructions().get(1);
            assertThat(userMessage.getMedia()).extracting(Media::getMimeType).containsExactly(Media.Format.IMAGE_PNG);
        }

        @Test
        @DisplayName("模型输出不可解析 — 返回 empty 由调用方决定语义，不抛异常")
        void callJsonWithImages_unparsable() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("{broken}"));

            Optional<Listing> result = modelCaller.callJsonWithImages(
                    ModelRouter.ROLE_VISION,
                    ModelCallScope.AUTO_LISTING,
                    "system",
                    "user",
                    List.of("http://example.com/a.jpg"),
                    Listing.class);

            assertThat(result).isEmpty();
        }

        /** 只用到 title，够验证反序列化走通即可。 */
        private record Listing(String title) {}
    }

    @Nested
    @DisplayName("callJson（带 scope 的文本结构化输出）")
    class ScopedCallJsonTests {

        @Test
        @DisplayName("纯文本 JSON 输出：解析成结构体并按 json_object 下发（视觉降级路径）")
        void callJson_parsesJsonWithResponseFormat() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("{\"title\":\"二手相机\"}"));

            Optional<Listing> result = modelCaller.callJson(
                    ModelRouter.ROLE_TEXT, ModelCallScope.AUTO_LISTING, "system", "user", Listing.class);

            assertThat(result).isPresent();
            assertThat(result.get().title()).isEqualTo("二手相机");

            var captor = ArgumentCaptor.forClass(Prompt.class);
            verify(chatModel).call(captor.capture());
            assertThat(captor.getValue().getOptions())
                    .isInstanceOfSatisfying(
                            OpenAiChatOptions.class,
                            options -> assertThat(options.getResponseFormat().getType())
                                    .isEqualTo(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT));
        }

        private record Listing(String title) {}
    }

    @Nested
    @DisplayName("预算记账")
    class BudgetAccountingTests {

        private InMemoryTokenBudgetStore budgetStore;
        private ModelCaller modelCaller;

        @BeforeEach
        void setUpBudgetStore() {
            budgetStore = new InMemoryTokenBudgetStore();
            modelCaller =
                    TestModelCaller.create(callLogRecorder, budgetStore, PropertyBindings.bind(AiProperties.class));
        }

        @Test
        @DisplayName("供应商回报用量 -> 按真实 prompt/completion 记账")
        void recordsRealUsage() {
            when(chatModel.call(any(Prompt.class))).thenReturn(responseWithUsage("回答", 120, 30));

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            var usage = budgetStore.getTodayUsage(ModelCallScope.CHAT.budgetScenario());
            assertThat(usage).isPresent();
            assertThat(usage.get().inputTokens()).isEqualTo(120);
            assertThat(usage.get().outputTokens()).isEqualTo(30);
            assertThat(usage.get().total()).isEqualTo(150);
        }

        @Test
        @DisplayName("供应商未回报用量 -> 退化为场景上限估算，预算不会静默不累计")
        void fallsBackToConfiguredEstimate() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("回答"));
            var props = PropertyBindings.bind(AiProperties.class, "budget.scenarios.chat.max-tokens-per-call", "1500");
            modelCaller = TestModelCaller.create(callLogRecorder, budgetStore, props);

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            var usage = budgetStore.getTodayUsage(ModelCallScope.CHAT.budgetScenario());
            assertThat(usage).isPresent();
            assertThat(usage.get().total()).isEqualTo(1500);
        }

        @Test
        @DisplayName("embedding 供应商回报 usage -> 按真实 prompt token 记账（成本报表不再恒 0）")
        void embedding_recordsReportedUsage() {
            when(embeddingModel.embedForResponse(List.of("二手手机"))).thenReturn(embeddingResponseWithUsage(12));

            List<Float> result = modelCaller.embed(embeddingModel, ModelCallScope.SEMANTIC, "二手手机");

            assertThat(result).containsExactly(0.5f, -0.25f);
            var usage = budgetStore.getTodayUsage(ModelCallScope.SEMANTIC.budgetScenario());
            assertThat(usage).isPresent();
            assertThat(usage.get().inputTokens()).isEqualTo(12);
            assertThat(usage.get().total()).isEqualTo(12);
            verify(callLogRecorder)
                    .record(
                            eq("SEMANTIC"),
                            anyString(),
                            anyString(),
                            isNull(),
                            anyLong(),
                            eq(12),
                            eq(0),
                            eq(0),
                            eq(true),
                            isNull());
        }

        @Test
        @DisplayName("embedding 未回报 usage -> 仍退化为场景上限估算，预算不会静默不累计")
        void embedding_fallsBackToConfiguredEstimate() {
            when(embeddingModel.embedForResponse(List.of("二手手机")))
                    .thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[] {0.5f}, 0))));
            var props =
                    PropertyBindings.bind(AiProperties.class, "budget.scenarios.semantic.max-tokens-per-call", "500");
            modelCaller = TestModelCaller.create(callLogRecorder, budgetStore, props);

            modelCaller.embed(embeddingModel, ModelCallScope.SEMANTIC, "二手手机");

            var usage = budgetStore.getTodayUsage(ModelCallScope.SEMANTIC.budgetScenario());
            assertThat(usage).isPresent();
            assertThat(usage.get().total()).isEqualTo(500);
        }

        @Test
        @DisplayName("调用失败不记账 —— 即使场景配置了上限估算也不计（故障期虚烧预算会把恢复后的场景锁死）")
        void failure_recordsNothing() {
            var props = PropertyBindings.bind(AiProperties.class, "budget.scenarios.chat.max-tokens-per-call", "1500");
            modelCaller = TestModelCaller.create(callLogRecorder, budgetStore, props);
            when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("provider down"));

            assertThatThrownBy(() -> modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user"))
                    .isInstanceOf(RuntimeException.class);

            assertThat(budgetStore.getTodayUsage(ModelCallScope.CHAT.budgetScenario()))
                    .isEmpty();
        }

        @Test
        @DisplayName("场景键与 @TokenBudget(scenario) 对齐：CHAT -> chat / AUTO_LISTING -> auto_listing")
        void scenarioKeysAlignWithBudgetConfig() {
            assertThat(ModelCallScope.CHAT.budgetScenario()).isEqualTo("chat");
            assertThat(ModelCallScope.AUTO_LISTING.budgetScenario()).isEqualTo("auto_listing");
            assertThat(ModelCallScope.SEMANTIC.budgetScenario()).isEqualTo("semantic");
            assertThat(ModelCallScope.KNOWLEDGE.budgetScenario()).isEqualTo("knowledge");
        }
    }

    @Nested
    @DisplayName("输出上限下发")
    class MaxTokensTests {

        private final InMemoryTokenBudgetStore budgetStore = new InMemoryTokenBudgetStore();

        @Test
        @DisplayName("scoped 调用把场景 maxTokensPerCall 真下发进 per-request options（生成长度有硬约束）")
        void scopedCall_sendsScenarioMaxTokens() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("回答"));
            var props = PropertyBindings.bind(AiProperties.class, "budget.scenarios.chat.max-tokens-per-call", "1500");
            var modelCaller = TestModelCaller.create(callLogRecorder, budgetStore, props);

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            var captor = ArgumentCaptor.forClass(Prompt.class);
            verify(chatModel).call(captor.capture());
            assertThat(captor.getValue().getOptions())
                    .isInstanceOfSatisfying(
                            OpenAiChatOptions.class,
                            options -> assertThat(options.getMaxTokens()).isEqualTo(1500));
        }

        @Test
        @DisplayName("场景无预算配置不下发 max_tokens（评测 Judge 等无 scope 重载行为不变）")
        void scopedCallWithoutConfig_leavesMaxTokensUnset() {
            when(chatModel.call(any(Prompt.class))).thenReturn(textResponse("回答"));

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            var captor = ArgumentCaptor.forClass(Prompt.class);
            verify(chatModel).call(captor.capture());
            assertThat(captor.getValue().getOptions()).isNull();
        }
    }

    @Nested
    @DisplayName("缓存命中 token 提取")
    class CacheReadTests {

        @Test
        @DisplayName("标准字段（prompt_tokens_details.cached_tokens 映射的 cacheRead）-> 落进调用日志命中列")
        void standardField_propagatesToCallLog() {
            when(chatModel.call(any(Prompt.class)))
                    .thenReturn(responseWithUsage("回答", new DefaultUsage(120, 30, 150, null, 96L, null)));

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            verify(callLogRecorder)
                    .record(
                            eq("CHAT"),
                            anyString(),
                            anyString(),
                            eq("回答"),
                            anyLong(),
                            eq(120),
                            eq(30),
                            eq(96),
                            eq(true),
                            isNull());
        }

        @Test
        @DisplayName("DeepSeek 非标字段（prompt_cache_hit_tokens 只在 nativeUsage）-> 回退提取，主链路命中率不恒 0")
        void deepseekNativeField_fallsBackToAdditionalProperties() {
            var nativeUsage = CompletionUsage.builder()
                    .promptTokens(120)
                    .completionTokens(30)
                    .totalTokens(150)
                    .putAdditionalProperty("prompt_cache_hit_tokens", JsonValue.from(64L))
                    .build();
            when(chatModel.call(any(Prompt.class)))
                    .thenReturn(responseWithUsage("回答", new DefaultUsage(120, 30, 150, nativeUsage, null, null)));

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            verify(callLogRecorder)
                    .record(
                            eq("CHAT"),
                            anyString(),
                            anyString(),
                            eq("回答"),
                            anyLong(),
                            eq(120),
                            eq(30),
                            eq(64),
                            eq(true),
                            isNull());
        }

        @Test
        @DisplayName("未回报命中字段 -> 记 0（不估算，与输入/输出同一口径）")
        void noCacheField_recordsZero() {
            when(chatModel.call(any(Prompt.class))).thenReturn(responseWithUsage("回答", 120, 30));

            modelCaller.callText(chatModel, ModelCallScope.CHAT, "system", "user");

            verify(callLogRecorder)
                    .record(
                            eq("CHAT"),
                            anyString(),
                            anyString(),
                            eq("回答"),
                            anyLong(),
                            eq(120),
                            eq(30),
                            eq(0),
                            eq(true),
                            isNull());
        }
    }

    private static ChatResponse responseWithUsage(String text, int promptTokens, int completionTokens) {
        return responseWithUsage(text, new DefaultUsage(promptTokens, completionTokens));
    }

    private static ChatResponse responseWithUsage(String text, DefaultUsage usage) {
        return new ChatResponse(
                List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder().usage(usage).build());
    }

    /** embedding 响应夹具：向量 + 供应商回报的 prompt token（completion 对 embedding 恒为 0）。 */
    private static EmbeddingResponse embeddingResponseWithUsage(int promptTokens) {
        return new EmbeddingResponse(
                List.of(new Embedding(new float[] {0.5f, -0.25f}, 0)),
                new EmbeddingResponseMetadata("text-embedding-v3", new DefaultUsage(promptTokens, 0)));
    }
}
