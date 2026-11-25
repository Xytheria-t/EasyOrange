package com.cartethyia.easyorange.ai.application.llm;

import static com.cartethyia.easyorange.ai.application.llm.ModelCallRecorder.UsageAccumulator;
import static com.cartethyia.easyorange.ai.application.llm.ModelCallRecorder.usageOf;

import com.cartethyia.easyorange.ai.application.llm.ModelCallRecorder.CallOutcome;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * 所有 LLM / Embedding 调用的唯一入口 —— 收敛六种调用形态（文本 / 流式 / 工具决策 / JSON / 多模态 / 向量化），
 * 避免每个服务重复组装 {@link Prompt}。按用途分四类消费方：决策（{@code ToolCallDecider}）、生成（两条链路）、
 * 向量化（检索与缓存）、评估（{@code Judge}）；检索的召回与融合不在这里（kNN / BM25 两条腿在 ES 适配器）。
 * 三类角色化调用（工具 / JSON / 多模态）经 {@link ModelRouter} 解析模型 bean，调用方只声明角色键；
 * 文本 / 流式 / 向量化只有一个候选 bean，仍由调用方直接注入。带 {@link ModelCallScope} 的方法一律经
 * {@link ModelCallRecorder} 执行（落 eo_ai_call_log 与场景预算记账），治理出口唯一；唯一例外是
 * {@link #callJson(String, String, String)}，专供 LLM-as-Judge 离线评估、不记账。按角色分隔的多轮消息走
 * {@link #callText(ChatModel, ModelCallScope, List)} 重载——历史不进单条 user 消息，前缀稳定才能命中供应商 KV cache 折扣计价。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ModelCaller {

    /** OpenAI 兼容协议 {@code tool_choice} 的枚举值：{@code required} = 必须从给定工具里选一个（见 {@link #toolOptions}）。 */
    private static final String TOOL_CHOICE_REQUIRED = "required";

    /** 熔断角色键 — 生成 / Embedding 各自一条；工具决策等角色化调用直接用角色名，换供应商不重置状态。 */
    private static final String CIRCUIT_GENERATION = "generation";

    private static final String CIRCUIT_EMBEDDING = "embedding";

    private final ModelCallRecorder callRecorder;
    private final ModelRouter modelRouter;
    private final ModelCallGuard callGuard;
    private final AiProperties aiProperties;
    private final ObjectMapper objectMapper;

    // ── 文本生成 ──

    /** 文本生成：system + user 两条消息，最常用的一档。 */
    public String callText(ChatModel chatModel, ModelCallScope scope, String systemPrompt, String userMessage) {
        return callText(chatModel, scope, systemUser(systemPrompt, userMessage));
    }

    /** 文本生成：消息列表由调用方给全。 */
    public String callText(ChatModel chatModel, ModelCallScope scope, List<Message> messages) {
        return callRecorder.record(
                scope, chatModel, joinTexts(messages), () -> callChatWithFallback(chatModel, scope, messages));
    }

    /** 流式文本生成：逐 token 回调，阻塞至流结束返回完整文本；记账方式同 {@link #callText}（Judge 不走流式调用）。 */
    public String callTextStream(
            ChatModel chatModel,
            ModelCallScope scope,
            String systemPrompt,
            String userMessage,
            Consumer<String> tokenConsumer) {
        return callTextStream(chatModel, scope, systemUser(systemPrompt, userMessage), tokenConsumer);
    }

    public String callTextStream(
            ChatModel chatModel, ModelCallScope scope, List<Message> messages, Consumer<String> tokenConsumer) {
        return callRecorder.record(
                scope,
                chatModel,
                joinTexts(messages),
                () -> callGuard.executeStreaming(CIRCUIT_GENERATION, () -> {
                    var collected = new StringBuilder();
                    var usage = new UsageAccumulator();
                    try {
                        chatModel.stream(new Prompt(messages, scopedOptions(chatModel, scope)))
                                .doOnNext(response -> {
                                    usage.accept(response);
                                    String token = textOf(response);
                                    if (!token.isEmpty()) {
                                        collected.append(token);
                                        tokenConsumer.accept(token);
                                    }
                                })
                                .blockLast();
                    } catch (ChatStreamAbortedException e) {
                        // 客户端离开时把已生成的半截回答带出去：上层据此把中断轮落会话历史，刷新后追问才有上下文
                        throw collected.isEmpty() ? e : new ChatStreamAbortedException(collected.toString(), e);
                    }
                    return new CallOutcome<>(collected.toString(), usage.result());
                }));
    }

    /** 生成侧的主备调用 — 主模型熔断 / 失败时切配置的 fallback bean；未配置则原样抛给外层降级。 */
    private CallOutcome<String> callChatWithFallback(
            ChatModel chatModel, ModelCallScope scope, List<Message> messages) {
        return callChatWithFallback(chatModel, model -> scopedOptions(model, scope), messages);
    }

    /** 主备共用的调用骨架 — options 按「实际要调的模型」现构：换模型后连接、模型名与输出上限一起换。 */
    private CallOutcome<String> callChatWithFallback(
            ChatModel chatModel, Function<ChatModel, @Nullable OpenAiChatOptions> options, List<Message> messages) {
        Supplier<CallOutcome<String>> primary =
                () -> chatOutcome(chatModel.call(new Prompt(messages, options.apply(chatModel))));
        // 惰性解析：fallback bean 配错时只在主模型真的失败后才暴露，不能拖垮健康的主链路
        Supplier<CallOutcome<String>> fallback = modelRouter.hasFallback()
                ? () -> {
                    ChatModel model = modelRouter
                            .chooseFallback()
                            .orElseThrow(() -> new IllegalStateException("fallback-model 已配置但 bean 未解析"));
                    return chatOutcome(model.call(new Prompt(messages, options.apply(model))));
                }
                : null;
        return callGuard.execute(CIRCUIT_GENERATION, primary, fallback);
    }

    // ── 工具调用与结构化输出 ──

    /** 原生 tool calling（带记账）：空列表 = 模型没调工具，由调用方按决策失败处理；只发请求不执行工具。
     * {@code role} 取 {@link ModelRouter} 的角色键常量。 */
    public List<AssistantMessage.ToolCall> requestToolCalls(
            String role, ModelCallScope scope, List<Message> messages, List<ToolCallback> toolCallbacks) {
        ChatModel chatModel = modelRouter.chooseForRole(role);
        return callRecorder.record(scope, chatModel, joinTexts(messages), () -> {
            ChatResponse response = callGuard.execute(
                    role,
                    () -> chatModel.call(
                            new Prompt(messages, toolOptions(chatModel, toolCallbacks, maxTokensOf(scope)))),
                    null);
            return new CallOutcome<>(toolCallsOf(response), usageOf(response));
        });
    }

    /** JSON 结构化输出（唯一不记账的调用）：追加 {@code response_format=json_object}，解析与降级由调用方承担。唯一调用方
     * {@code Judge} 只在金标准用例集回归跑批里跑，记账会把评估成本记进业务场景的成本报表、还要额外配评估场景预算，故刻意账外。 */
    public String callJson(String role, String systemPrompt, String userMessage) {
        ChatModel chatModel = modelRouter.chooseForRole(role);
        ChatResponse response = callGuard.execute(
                role,
                () -> chatModel.call(new Prompt(systemUser(systemPrompt, userMessage), jsonOptions(chatModel, null))),
                null);
        return textOf(response);
    }

    /** 文本结构化输出（带记账 + 主备）：与 {@link #callJsonWithImages} 同一解析逻辑，供视觉不可用时的纯文本降级。 */
    public <T> Optional<T> callJson(
            String role, ModelCallScope scope, String systemPrompt, String userMessage, Class<T> responseType) {
        ChatModel chatModel = modelRouter.chooseForRole(role);
        String json = callRecorder.record(
                scope,
                chatModel,
                systemPrompt + userMessage,
                () -> callChatWithFallback(
                        chatModel,
                        model -> jsonOptions(model, maxTokensOf(scope)),
                        systemUser(systemPrompt, userMessage)));
        return parseJson(scope, json, responseType);
    }

    /** 多模态结构化输出：图片与「要哪些字段」同一次请求给到视觉模型。刻意不做「视觉模型写自由文本、文本模型再转
     * JSON」两段式 —— 第二次调用看不到图片，多付一次调用的钱与延迟，还丢掉没写进文字的画面细节。主备不在这里做：
     * 全局 fallback 是文本 bean、未必支持视觉，视觉降级由发布链路换角色重试承担。 */
    public <T> Optional<T> callJsonWithImages(
            String role,
            ModelCallScope scope,
            String systemPrompt,
            String userText,
            List<String> imageUrls,
            Class<T> responseType) {
        ChatModel chatModel = modelRouter.chooseForRole(role);
        Message userMessage = UserMessage.builder()
                .text(userText)
                .media(MediaResolver.of(imageUrls))
                .build();
        // 记账摘要只含文本：图片是 data URL（MB 级、每次上传都不同），进摘要既算不动也无去重价值
        String json = callRecorder.record(
                scope,
                chatModel,
                systemPrompt + userText,
                () -> callGuard.execute(
                        role,
                        () -> chatOutcome(chatModel.call(new Prompt(
                                systemUser(systemPrompt, userMessage), jsonOptions(chatModel, maxTokensOf(scope))))),
                        null));
        return parseJson(scope, json, responseType);
    }

    // ── 向量化 ──

    /** 文本向量化（ES kNN 需要的 {@code List<Float>} 形态），响应不落库只记成功与否。必须走 {@code embedForResponse}：
     * {@code embed(String)} 把 metadata 丢在中间层、usage 取不到，报表里 embedding 一行永远是 0。 */
    public List<Float> embed(EmbeddingModel embeddingModel, ModelCallScope scope, String text) {
        // 加前缀把 embedding 与 chat 的 prompt 摘要在报表里隔开，同段文本两种调用的 hash 不撞
        return callRecorder.record(scope, embeddingModel, "embed:" + text, () -> {
            EmbeddingResponse response =
                    callGuard.execute(CIRCUIT_EMBEDDING, () -> embeddingModel.embedForResponse(List.of(text)), null);
            return new CallOutcome<>(toFloatList(response.getResult().getOutput()), usageOf(response));
        });
    }

    /** 批量向量化 — 整批一条供应商调用、一条记账日志（摄取侧一次 N 块），返回顺序与入参一致；失败整批抛出。 */
    public List<List<Float>> embedBatch(EmbeddingModel embeddingModel, ModelCallScope scope, List<String> texts) {
        // 摘要取整批文本：prompt_hash 的用途是去重与回归取回原文，只记块数会让所有同规模批次并成报表一行
        return callRecorder.record(scope, embeddingModel, "embed-batch:" + String.join("\n", texts), () -> {
            EmbeddingResponse response =
                    callGuard.execute(CIRCUIT_EMBEDDING, () -> embeddingModel.embedForResponse(texts), null);
            var vectors = response.getResults().stream()
                    .map(embedding -> toFloatList(embedding.getOutput()))
                    .toList();
            return new CallOutcome<>(vectors, usageOf(response));
        });
    }

    // ── 消息与响应搬运 ──

    private static List<Message> systemUser(String systemPrompt, String userMessage) {
        return systemUser(systemPrompt, new UserMessage(userMessage));
    }

    private static List<Message> systemUser(String systemPrompt, Message userMessage) {
        return List.of(new SystemMessage(systemPrompt), userMessage);
    }

    private static String joinTexts(List<Message> messages) {
        return messages.stream().map(Message::getText).collect(Collectors.joining("\n"));
    }

    /** 响应的结果槽位；没有结果时为 null（流式分片尤其常见只有 metadata 没有 result），两个取值方法共用这一处判空。 */
    private static @Nullable Generation resultOf(@Nullable ChatResponse response) {
        return response == null ? null : response.getResult();
    }

    /** 模型文本输出；没有结果时回退空串。 */
    private static String textOf(@Nullable ChatResponse response) {
        var result = resultOf(response);
        return result == null ? "" : result.getOutput().getText();
    }

    private static CallOutcome<String> chatOutcome(@Nullable ChatResponse response) {
        return new CallOutcome<>(textOf(response), usageOf(response));
    }

    /** 模型请求的工具调用（可能为空：模型直接回了文本）；供应商未回结果同样为空。 */
    private static List<AssistantMessage.ToolCall> toolCallsOf(@Nullable ChatResponse response) {
        var result = resultOf(response);
        return result == null ? List.of() : result.getOutput().getToolCalls();
    }

    private static List<Float> toFloatList(float[] vector) {
        var list = new ArrayList<Float>(vector.length);
        for (float value : vector) {
            list.add(value);
        }
        return list;
    }

    /** 解析模型返回的 JSON；空内容或解析失败返回 empty（调用方据此降级，不打断主流程）；不合 schema 与「模型不可用」同一结果，需要区分用 {@link #callJson}。 */
    private <T> Optional<T> parseJson(ModelCallScope scope, @Nullable String json, Class<T> responseType) {
        try {
            if (json == null || json.isBlank()) {
                log.warn("action=ai_json_empty, scope={}, message=模型返回空内容", scope);
                return Optional.empty();
            }
            return Optional.ofNullable(objectMapper.readValue(json, responseType));
        } catch (Exception e) {
            log.warn("action=ai_json_unparsable, scope={}, reason={}", scope, e.getMessage());
            return Optional.empty();
        }
    }

    // ── per-request options ──

    /** per-request options 统一入口：先下发场景 {@code max_tokens} 再继承模型名 —— 只有这个顺序能让三种 options
     * 复用同一段模板。 */
    private static OpenAiChatOptions.Builder options(ChatModel chatModel, @Nullable Integer maxTokens) {
        var builder = OpenAiChatOptions.builder();
        if (maxTokens != null) {
            builder.maxTokens(maxTokens);
        }
        return inheritConnection(builder, chatModel);
    }

    /** 继承模型的连接与模型名 —— 只设业务字段时 {@code model} 为 null，openai-java 回退到 SDK 默认模型名（{@code
     * gpt-5-mini}），非 OpenAI 供应商直接 404、AI 调用整体静默降级。 */
    private static OpenAiChatOptions.Builder inheritConnection(OpenAiChatOptions.Builder builder, ChatModel chatModel) {
        if (chatModel instanceof OpenAiChatModel openAiModel) {
            OpenAiChatOptions defaults = openAiModel.getOptions();
            builder.baseUrl(defaults.getBaseUrl()).apiKey(defaults.getApiKey()).model(defaults.getModel());
        }
        return builder;
    }

    /** 场景的单次调用输出上限；无配置或非正返回 null（不下发，保持供应商默认）。刻意不受 {@code budget.enabled} 控制：
     * 那个开关关的是预算治理（预检 + 记账），而 {@code max_tokens} 是供应商侧硬约束 —— 跟着关掉等于「省统计」变「放开成本」。 */
    private @Nullable Integer maxTokensOf(ModelCallScope scope) {
        var configured = aiProperties.budget().resolve(scope.budgetScenario());
        return configured != null && configured.maxTokensPerCall() > 0 ? configured.maxTokensPerCall() : null;
    }

    /** scoped 调用的 per-request options —— 输出上限按场景预算真下发（{@code max_tokens}），与预算前置检查 / 记账共用同一份
     * 配置：供应商侧截断输出，最坏单次成本由此封顶；无配置返回 null 且不继承连接，避免只有连接字段的 options 把「没配」伪装成「配了」。 */
    private @Nullable OpenAiChatOptions scopedOptions(ChatModel chatModel, ModelCallScope scope) {
        Integer maxTokens = maxTokensOf(scope);
        return maxTokens == null ? null : options(chatModel, maxTokens).build();
    }

    private static OpenAiChatOptions jsonOptions(ChatModel chatModel, @Nullable Integer maxTokens) {
        return options(chatModel, maxTokens)
                .responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT)
                        .build())
                .build();
    }

    /** 工具决策请求选项 —— {@code tool_choice} 显式 {@code required}：ReAct 每轮的产物契约就是「一个工具调用」，
     * {@code auto} 下模型仍可能回纯文本，协议层要求后失败模式从「降级」变成「不可能发生」。 */
    private static OpenAiChatOptions toolOptions(
            ChatModel chatModel, List<ToolCallback> toolCallbacks, @Nullable Integer maxTokens) {
        return options(chatModel, maxTokens)
                .toolCallbacks(toolCallbacks)
                .toolChoice(TOOL_CHOICE_REQUIRED)
                .build();
    }
}
