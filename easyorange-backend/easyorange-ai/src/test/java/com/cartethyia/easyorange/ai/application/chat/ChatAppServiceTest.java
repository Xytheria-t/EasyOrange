package com.cartethyia.easyorange.ai.application.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.cartethyia.easyorange.ai.application.chat.ChatToolLoop.Input;
import com.cartethyia.easyorange.ai.application.chat.ChatToolLoop.Result;
import com.cartethyia.easyorange.ai.application.dto.ChatAnswer;
import com.cartethyia.easyorange.ai.application.dto.ChatRequest;
import com.cartethyia.easyorange.ai.application.llm.ModelCaller;
import com.cartethyia.easyorange.ai.application.toolcall.ChatStreamHandler;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopOutcome;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.model.ChatSource;
import com.cartethyia.easyorange.ai.domain.model.ChatTurn;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.ProductDetail;
import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import com.cartethyia.easyorange.ai.domain.model.ToolCallStepView;
import com.cartethyia.easyorange.ai.domain.model.ToolLoopOutcomeView;
import com.cartethyia.easyorange.ai.domain.port.ChatSessionPort;
import com.cartethyia.easyorange.ai.domain.port.PromptRegistryPort;
import com.cartethyia.easyorange.ai.domain.port.SemanticCachePort;
import com.cartethyia.easyorange.ai.domain.port.TokenBudgetStorePort;
import com.cartethyia.easyorange.ai.domain.repository.UserPreferenceRepository;
import com.cartethyia.easyorange.ai.testsupport.PropertyBindings;
import com.cartethyia.easyorange.ai.testsupport.TestPromptRegistry;
import com.cartethyia.easyorange.common.exception.BusinessException;
import com.cartethyia.easyorange.common.security.AuthUser;
import com.cartethyia.easyorange.framework.lock.DistributedLockPort;
import com.cartethyia.easyorange.framework.lock.LockAcquisitionException;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatModel;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChatAppService (工具循环编排) -> 测试")
class ChatAppServiceTest {

    /** 语义缓存的查询向量桩值 — 非空即表示「缓存可用」。 */
    private static final List<Float> QUERY_EMBEDDING = List.of(0.1f, 0.2f);

    /** 登录身份桩值：Controller 在 servlet 线程解析后显式传进服务层（缺失即 401，服务层不读安全上下文）。 */
    private static final AuthUser AUTH_USER = new AuthUser("user-42", "tester");

    @Mock
    private ChatModel chatModel;

    /** 用真实桩而非 mock：{@code PromptRegistryPort.require} 是接口 default 方法，mock 会把它拦成 null。 */
    private final PromptRegistryPort promptRegistry = new TestPromptRegistry();

    @Mock
    private ModelCaller modelCaller;

    @Mock
    private SemanticCachePort semanticCache;

    @Mock
    private ChatSessionPort sessionStore;

    @Mock
    private UserPreferenceRepository preferenceRepository;

    @Mock
    private ChatToolLoop toolCallLoop;

    @Mock
    private ChatTokenBudget budgetGuard;

    private AiProperties aiProperties;
    private Cache<String, ChatAnswer> staleCache;
    private SimpleMeterRegistry meterRegistry;
    private ChatAppService chatService;

    @BeforeEach
    void setUp() {
        aiProperties = PropertyBindings.bind(AiProperties.class);
        staleCache = Caffeine.newBuilder().build();
        meterRegistry = new SimpleMeterRegistry();
        chatService = newChatService(new DistributedLockPort() {
            @Override
            public <T> T executeWithLocks(List<String> lockKeys, long waitTimeoutSeconds, LockOperation<T> operation) {
                return operation.execute();
            }
        });
        // 部分用例（空问题/预算超限/缓存命中）走不到循环，lenient 允许默认桩未被消费
        lenient()
                .when(toolCallLoop.run(any(Input.class)))
                .thenReturn(new Result(List.of(), List.of(), List.of(), ToolLoopOutcome.FINISHED, 1, List.of()));
        // 缓存未命中才原子预留；预算超限用例会显式覆盖为 null
        lenient().when(budgetGuard.tryReserve(anyString())).thenReturn(TokenBudgetStorePort.TokenReservation.NOOP);
    }

    @Test
    @DisplayName("指标构造期注册 —— degraded 按原因全集、busy/aborted 一次性建齐（热路径零查找）")
    void meters_registeredAtConstruction() {
        assertThat(meterRegistry
                        .get("easyorange.ai.chat.degraded")
                        .tag("reason", "stale")
                        .counter()
                        .count())
                .isZero();
        assertThat(meterRegistry
                        .get("easyorange.ai.chat.degraded")
                        .tag("reason", "unavailable")
                        .counter()
                        .count())
                .isZero();
        assertThat(meterRegistry
                        .get("easyorange.ai.chat.session.busy")
                        .counter()
                        .count())
                .isZero();
        assertThat(meterRegistry
                        .get("easyorange.ai.chat.stream.aborted")
                        .counter()
                        .count())
                .isZero();
    }

    @Test
    @DisplayName("知识类问题 -> 循环产出知识命中 -> 回答带引用来源")
    void answer_withKnowledgeRetrieval() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(
                        List.of(new KnowledgeHit("kb-0002", "退款规则", "7 天无理由…", 0.95)),
                        List.of(),
                        List.of(),
                        ToolLoopOutcome.FINISHED,
                        2,
                        List.of()));
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("签收后 7 天内支持无理由退货 [来源:退款规则]");

        ChatAnswer answer = chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId());

        assertThat(answer.answer()).contains("[来源:退款规则]");
        assertThat(answer.sources()).containsExactly(new ChatSource(ChatSource.Type.KNOWLEDGE, "kb-0002", "退款规则"));
        // 一轮对话一次写入（提问 + 回答），不留半轮记忆
        verify(sessionStore)
                .saveTurns(
                        AUTH_USER.userId(),
                        "sess-1",
                        List.of(ChatTurn.user("怎么退款？"), ChatTurn.assistant(answer.answer())));
        verify(semanticCache).store(any(), any(), anyString(), anyList(), any());
        // 循环输入：问题与会话 ID 透传
        ArgumentCaptor<Input> input = ArgumentCaptor.forClass(Input.class);
        verify(toolCallLoop).run(input.capture());
        assertThat(input.getValue().question()).isEqualTo("怎么退款？");
        assertThat(input.getValue().sessionId()).isEqualTo("sess-1");
    }

    @Test
    @DisplayName("找货类问题 -> 循环产出商品命中 -> 引用来源为商品，商品块进 prompt")
    @SuppressWarnings("unchecked")
    void answer_withProductRetrieval() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(
                        List.of(),
                        List.of(new ProductHit("p-1", "MacBook Air M1", BigDecimal.valueOf(4200), "数码", "九五新", 0.83)),
                        List.of(),
                        ToolLoopOutcome.FINISHED,
                        2,
                        List.of()));
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("这几件在预算内：MacBook Air M1 [来源:MacBook Air M1]");

        ChatAnswer answer = chatService.answer(new ChatRequest("想找 5000 以内的笔记本", "sess-1", false), AUTH_USER.userId());

        assertThat(answer.sources()).containsExactly(new ChatSource(ChatSource.Type.PRODUCT, "p-1", "MacBook Air M1"));

        // 循环召回的在售商品必须真的进 prompt（块内形状见 ChatPromptAssemblerTest）
        ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
        verify(modelCaller).callText(any(), any(), captor.capture());
        assertThat(captor.getValue().getLast().getText()).contains("<product_hits>", "[p-1]");
    }

    @Test
    @DisplayName("product_detail 轮次的详情 -> <product_details> 块进 prompt（推荐理由有描述可依）")
    @SuppressWarnings("unchecked")
    void answer_injectsProductDetails() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(
                        List.of(),
                        List.of(new ProductHit("p-1", "MacBook Air M1", BigDecimal.valueOf(4200), "数码", "九五新", 0.83)),
                        List.of(new ProductDetail(
                                "p-1",
                                "MacBook Air M1",
                                "M1 芯片，95 新无磕碰，电池循环 32 次",
                                BigDecimal.valueOf(4200),
                                "数码",
                                "九五新",
                                "上海",
                                "liming",
                                "ONLINE")),
                        ToolLoopOutcome.FINISHED,
                        3,
                        List.of()));
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("推荐 MacBook [来源:MacBook Air M1]");

        chatService.answer(new ChatRequest("想找 5000 以内的笔记本", "sess-1", false), AUTH_USER.userId());

        // product_detail 轮次的观察要真的进 prompt（块内形状见 ChatPromptAssemblerTest）
        ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
        verify(modelCaller).callText(any(), any(), captor.capture());
        assertThat(captor.getValue().getLast().getText()).contains("<product_details>", "[p-1]");
    }

    @Test
    @DisplayName("多来源合并 -> 商品优先，同名的知识与商品各占一条（按标题去重会误删其一）")
    void answer_mergesSourcesFromLoopResult() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(
                        List.of(new KnowledgeHit("kb-0007", "交易规则", "平台担保交易…", 0.9)),
                        List.of(new ProductHit("p-1", "交易规则", null, null, null, 0.5)),
                        List.of(),
                        ToolLoopOutcome.FINISHED,
                        3,
                        List.of()));
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("担保交易保障双方 [来源:交易规则]");

        ChatAnswer answer =
                chatService.answer(new ChatRequest("5000 的笔记本有吗？平台怎么保障交易？", "sess-1", false), AUTH_USER.userId());

        // 商品排在前面：找货是主链路，不该被同名的规则来源挤掉
        assertThat(answer.sources())
                .containsExactly(
                        new ChatSource(ChatSource.Type.PRODUCT, "p-1", "交易规则"),
                        new ChatSource(ChatSource.Type.KNOWLEDGE, "kb-0007", "交易规则"));
    }

    @Test
    @DisplayName("来源截断到 3 条，商品优先占位（规则来源挤不掉主链路候选）")
    void answer_limitsSourcesWithProductsFirst() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(
                        List.of(new KnowledgeHit("kb-1", "规则一", "…", 0.9), new KnowledgeHit("kb-2", "规则二", "…", 0.8)),
                        List.of(
                                new ProductHit("p-1", "商品一", null, null, null, 0.7),
                                new ProductHit("p-2", "商品二", null, null, null, 0.6),
                                new ProductHit("p-3", "商品三", null, null, null, 0.5)),
                        List.of(),
                        ToolLoopOutcome.FINISHED,
                        4,
                        List.of()));
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("回答");

        ChatAnswer answer = chatService.answer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId());

        assertThat(answer.sources()).extracting(ChatSource::id).containsExactly("p-1", "p-2", "p-3");
    }

    @Test
    @DisplayName("闲聊 -> 循环无召回，直接回答")
    void answer_noTool() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("在的，有什么可以帮你？");

        ChatAnswer answer = chatService.answer(new ChatRequest("在吗？", "sess-1", false), AUTH_USER.userId());

        assertThat(answer.answer()).isEqualTo("在的，有什么可以帮你？");
        assertThat(answer.sources()).isEmpty();
    }

    @Test
    @DisplayName("语义缓存命中 -> 不进循环直接返回，且不再写回")
    void answer_cacheHit() {
        ChatAnswer cached = new ChatAnswer("缓存回答", List.of(), "sess-1", false);
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.of(cached));

        ChatAnswer answer = chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId());

        assertThat(answer).isEqualTo(cached);
        verify(modelCaller, never()).callText(any(), any(), anyList());
        verify(toolCallLoop, never()).run(any());
        verify(semanticCache, never()).store(any(), any(), anyString(), anyList(), any());
    }

    @Test
    @DisplayName("预算耗尽时缓存命中仍可服务 —— 命中不产生供应商生成费用，不该被预算闸门挡住")
    void answer_cacheHitServedEvenWhenBudgetExhausted() {
        ChatAnswer cached = new ChatAnswer("缓存回答", List.of(), "sess-1", false);
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.of(cached));

        ChatAnswer answer = chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId());

        assertThat(answer).isEqualTo(cached);
        // 缓存探查在预算预留之前：即便预算已耗尽（mock 默认返回 null），这次请求也不会触碰预算闸门
        verify(budgetGuard, never()).tryReserve(anyString());
    }

    @Test
    @DisplayName("缓存读写都按当前用户分桶（回答注入了该用户的偏好，跨桶命中即串号）")
    void answer_cacheUsesUserBucket() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("回答");

        chatService.answer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId());

        verify(semanticCache).lookUp(eq(ModelCallScope.CHAT), eq(AUTH_USER.userId()), anyString(), anyList(), any());
        verify(semanticCache).store(eq(ModelCallScope.CHAT), eq(AUTH_USER.userId()), anyString(), anyList(), any());
    }

    @Test
    @DisplayName("stale 兜底也按用户分桶（A 的旧回答不会被返给 B）")
    void answer_staleFallbackIsUserScoped() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("A 的回答");

        // A 成功一次（写入 stale），B 同样问一遍并让模型故障 -> B 拿不到 A 的旧回答
        chatService.answer(new ChatRequest("问题", "sess-1", false), "user-a");
        when(modelCaller.callText(any(), any(), anyList())).thenThrow(new RuntimeException("供应商超时"));
        ChatAnswer degraded = chatService.answer(new ChatRequest("问题", "sess-2", false), "user-b");

        assertThat(degraded.degraded()).isTrue();
        assertThat(degraded.answer()).isEqualTo(ChatAnswer.UNAVAILABLE_TEXT);
    }

    @Test
    @DisplayName("语义缓存命中 -> sessionId 换成本次请求的（缓存的是回答内容，不是会话身份）")
    void answer_cacheHit_usesCurrentSessionId() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any()))
                .thenReturn(Optional.of(new ChatAnswer(
                        "缓存回答", List.of(new ChatSource(ChatSource.Type.KNOWLEDGE, "kb-9", "来源A")), "sess-旧", false)));

        ChatAnswer answer = chatService.answer(new ChatRequest("怎么退款？", "sess-新", false), AUTH_USER.userId());

        assertThat(answer.answer()).isEqualTo("缓存回答");
        assertThat(answer.sources()).containsExactly(new ChatSource(ChatSource.Type.KNOWLEDGE, "kb-9", "来源A"));
        assertThat(answer.sessionId()).isEqualTo("sess-新");
    }

    @Test
    @DisplayName("未命中 -> 命中查找与写入共用同一次向量化（不重复 embedding）")
    void answer_cacheMiss_embedsOnce() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("回答");

        chatService.answer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId());

        verify(semanticCache, times(1)).embedQuery(anyString());
        verify(semanticCache).store(any(), any(), anyString(), eq(QUERY_EMBEDDING), any());
    }

    @Test
    @DisplayName("regenerate -> 跳过语义缓存查找，但照常向量化并回填（重新生成的新回答成为缓存）")
    void answer_regenerateSkipsLookUpButWritesBack() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("回答");

        chatService.answer(new ChatRequest("问题", "sess-1", true), AUTH_USER.userId());

        verify(semanticCache, never()).lookUp(any(), any(), anyString(), anyList(), any());
        verify(semanticCache).store(any(), any(), eq("问题"), eq(QUERY_EMBEDDING), any());
        // 没查找就没进命中率分母，但绕过本身要有计数 —— 重新生成的频次靠它才看得见
        assertThat(meterRegistry
                        .get("easyorange.ai.semantic.cache")
                        .tag("outcome", "bypass")
                        .counter()
                        .count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("流式回答 -> step/token/sources/done 事件依次回调")
    void stream_happyPath() {
        when(toolCallLoop.run(any())).thenAnswer(invocation -> {
            Input input = invocation.getArgument(0);
            input.streamHandler().onStep(new ToolCallStepView(1, "knowledge_search", "查退款规则", "命中 1 条"));
            return new Result(
                    List.of(new KnowledgeHit("kb-0002", "退款规则", "7 天无理由…", 0.95)),
                    List.of(),
                    List.of(),
                    ToolLoopOutcome.FINISHED,
                    2,
                    List.of());
        });
        when(modelCaller.callTextStream(any(), any(), anyList(), any())).thenAnswer(invocation -> {
            Consumer<String> consumer = invocation.getArgument(3);
            consumer.accept("可以");
            consumer.accept("退款");
            return "可以退款";
        });

        var tokens = new StringBuilder();
        AtomicReference<List<ChatSource>> sources = new AtomicReference<>();
        AtomicReference<String> done = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        AtomicInteger degraded = new AtomicInteger();
        List<ToolCallStepView> steps = new ArrayList<>();
        chatService.streamAnswer(
                new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
                    @Override
                    public void onStep(ToolCallStepView step) {
                        steps.add(step);
                    }

                    @Override
                    public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

                    @Override
                    public void onToken(String token) {
                        tokens.append(token);
                    }

                    @Override
                    public void onDegraded() {
                        degraded.incrementAndGet();
                    }

                    @Override
                    public void onSources(List<ChatSource> src) {
                        sources.set(src);
                    }

                    @Override
                    public void onDone(String fullAnswer) {
                        done.set(fullAnswer);
                    }

                    @Override
                    public void onError(String message) {
                        error.set(message);
                    }
                });

        assertThat(tokens.toString()).isEqualTo("可以退款");
        assertThat(steps).extracting(ToolCallStepView::tool).containsExactly("knowledge_search");
        assertThat(sources.get()).containsExactly(new ChatSource(ChatSource.Type.KNOWLEDGE, "kb-0002", "退款规则"));
        assertThat(done.get()).isEqualTo("可以退款");
        assertThat(error.get()).isNull();
        // 实时生成不是降级：不发 degraded 事件
        assertThat(degraded.get()).isZero();

        // 流式工作在另一个线程上跑，身份只能靠入参带进来：这条断言锁住「Controller 传了 -> 循环用上了」，
        // 否则长期偏好不加载、remember_preference 写不进库、trace 的 userId 为空
        ArgumentCaptor<Input> input = ArgumentCaptor.forClass(Input.class);
        verify(toolCallLoop).run(input.capture());
        assertThat(input.getValue().userId()).isEqualTo(AUTH_USER.userId());
        verify(preferenceRepository).findByUserId(AUTH_USER.userId());
    }

    @Test
    @DisplayName("流式语义缓存命中 -> 不进循环，按固定块回放 token 并重放 sources（事件顺序与实时生成一致）")
    void stream_cacheHit_replays() {
        var cached = new ChatAnswer(
                "缓存回答内容", List.of(new ChatSource(ChatSource.Type.KNOWLEDGE, "kb-1", "来源A")), "sess-旧", false);
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.of(cached));

        List<String> events = new ArrayList<>();
        chatService.streamAnswer(
                new ChatRequest("怎么退款？", "sess-新", false), AUTH_USER.userId(), new ChatStreamHandler() {
                    @Override
                    public void onStep(ToolCallStepView step) {
                        events.add("step");
                    }

                    @Override
                    public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

                    @Override
                    public void onToken(String token) {
                        events.add("token:" + token);
                    }

                    @Override
                    public void onDegraded() {
                        events.add("degraded");
                    }

                    @Override
                    public void onSources(List<ChatSource> sources) {
                        events.add("sources");
                    }

                    @Override
                    public void onDone(String fullAnswer) {
                        events.add("done");
                    }

                    @Override
                    public void onError(String message) {
                        events.add("error:" + message);
                    }
                });

        // 命中即回放：不进循环、不再调模型、不写会话记忆、不再写回缓存（与非流式命中同口径）
        verify(toolCallLoop, never()).run(any());
        verify(modelCaller, never()).callTextStream(any(), any(), anyList(), any());
        verify(sessionStore, never()).saveTurns(anyString(), anyString(), anyList());
        verify(semanticCache, never()).store(any(), any(), anyString(), anyList(), any());
        // 查找走同一分桶与类型契约（缓存按用户分桶，回答注入了该用户的偏好）
        verify(semanticCache)
                .lookUp(
                        eq(ModelCallScope.CHAT),
                        eq(AUTH_USER.userId()),
                        eq("怎么退款？"),
                        eq(QUERY_EMBEDDING),
                        eq(ChatAnswer.class));
        // 事件序列：sources 先行，token 随后拼回完整回答，done 收尾；无 step（没进循环）、无 error
        assertThat(events.getFirst()).isEqualTo("sources");
        assertThat(events.get(1)).startsWith("token:");
        assertThat(events.getLast()).isEqualTo("done");
        assertThat(events).noneMatch("step"::equals);
        assertThat(events).noneMatch(e -> e.startsWith("error"));
        // 正常缓存命中不是降级：不能误发 degraded 事件
        assertThat(events).doesNotContain("degraded");
        String tokens = events.stream()
                .filter(e -> e.startsWith("token:"))
                .map(e -> e.substring("token:".length()))
                .collect(Collectors.joining());
        assertThat(tokens).isEqualTo("缓存回答内容");
    }

    @Test
    @DisplayName("流式语义缓存未命中 -> 照常流式生成，成功后把完整回答（含 sources）写回缓存")
    void stream_cacheMiss_storesAfterGeneration() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(
                        List.of(new KnowledgeHit("kb-2", "规则B", "内容B", 0.9)),
                        List.of(),
                        List.of(),
                        ToolLoopOutcome.FINISHED,
                        1,
                        List.of()));
        when(modelCaller.callTextStream(any(), any(), anyList(), any())).thenReturn("生成的回答");

        AtomicReference<String> done = new AtomicReference<>();
        chatService.streamAnswer(
                new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
                    @Override
                    public void onStep(ToolCallStepView step) {}

                    @Override
                    public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

                    @Override
                    public void onToken(String token) {}

                    @Override
                    public void onSources(List<ChatSource> sources) {}

                    @Override
                    public void onDone(String fullAnswer) {
                        done.set(fullAnswer);
                    }

                    @Override
                    public void onError(String message) {}
                });

        assertThat(done.get()).isEqualTo("生成的回答");
        ArgumentCaptor<ChatAnswer> stored = ArgumentCaptor.forClass(ChatAnswer.class);
        verify(semanticCache)
                .store(
                        eq(ModelCallScope.CHAT),
                        eq(AUTH_USER.userId()),
                        eq("怎么退款？"),
                        eq(QUERY_EMBEDDING),
                        stored.capture());
        assertThat(stored.getValue().answer()).isEqualTo("生成的回答");
        assertThat(stored.getValue().sources())
                .containsExactly(new ChatSource(ChatSource.Type.KNOWLEDGE, "kb-2", "规则B"));
        assertThat(stored.getValue().degraded()).isFalse();
    }

    @Test
    @DisplayName("流式 regenerate -> 与非流式同口径：跳过查找、照常回填")
    void stream_regenerate_writesBack() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(modelCaller.callTextStream(any(), any(), anyList(), any())).thenReturn("回答");

        chatService.streamAnswer(new ChatRequest("问题", "sess-1", true), AUTH_USER.userId(), new StreamHandlerStub());

        verify(semanticCache, never()).lookUp(any(), any(), anyString(), anyList(), any());
        verify(semanticCache).store(any(), any(), eq("问题"), eq(QUERY_EMBEDDING), any());
    }

    @Test
    @DisplayName("机器主体（评估跑批）-> 原样透传给循环，会话与缓存按同一主体分桶")
    void stream_machineSubjectPassesThrough() {
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(List.of(), List.of(), List.of(), ToolLoopOutcome.FINISHED, 1, List.of()));
        when(modelCaller.callTextStream(any(), any(), anyList(), any())).thenReturn("回答");

        chatService.streamAnswer(
                new ChatRequest("问题", "sess-1", false), ChatToolLoop.MACHINE_SUBJECT, new StreamHandlerStub());

        ArgumentCaptor<Input> input = ArgumentCaptor.forClass(Input.class);
        verify(toolCallLoop).run(input.capture());
        assertThat(input.getValue().userId()).isEqualTo(ChatToolLoop.MACHINE_SUBJECT);
    }

    @Test
    @DisplayName("流式回答 -> 预算超限（预留失败）走 onError 降级")
    void stream_budgetExceeded() {
        when(budgetGuard.tryReserve(anyString())).thenReturn(null);

        AtomicReference<String> error = new AtomicReference<>();
        chatService.streamAnswer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {}

            @Override
            public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

            @Override
            public void onToken(String token) {}

            @Override
            public void onSources(List<ChatSource> sources) {}

            @Override
            public void onDone(String fullAnswer) {}

            @Override
            public void onError(String message) {
                error.set(message);
            }
        });

        assertThat(error.get()).contains("预算");
        verify(modelCaller, never()).callTextStream(any(), any(), anyList(), any());
    }

    @Test
    @DisplayName("客户端断流中止 -> 静默收尾：不回 onError、不计入 chat.degraded（刷新不再污染降级率）")
    void stream_clientAborted_isNotDegraded() {
        when(toolCallLoop.run(any(Input.class)))
                .thenThrow(new ChatStreamAbortedException(new java.io.IOException("broken pipe")));

        AtomicReference<String> error = new AtomicReference<>();
        AtomicReference<String> done = new AtomicReference<>();
        chatService.streamAnswer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {}

            @Override
            public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

            @Override
            public void onToken(String token) {}

            @Override
            public void onSources(List<ChatSource> sources) {}

            @Override
            public void onDone(String fullAnswer) {
                done.set(fullAnswer);
            }

            @Override
            public void onError(String message) {
                error.set(message);
            }
        });

        assertThat(error.get()).isNull();
        assertThat(done.get()).isNull();
        assertThat(meterRegistry
                        .counter("easyorange.ai.chat.degraded", "reason", "unavailable")
                        .count())
                .isZero();
        assertThat(meterRegistry.counter("easyorange.ai.chat.stream.aborted").count())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("生成阶段客户端断流 -> 半截回答照落会话历史后静默收尾（刷新后追问不丢上下文）")
    void stream_clientAbortedDuringGeneration_savesPartialTurn() {
        when(modelCaller.callTextStream(any(), any(), anyList(), any()))
                .thenThrow(new ChatStreamAbortedException("半截回答", new java.io.IOException("broken pipe")));

        chatService.streamAnswer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId(), noopHandler());

        verify(sessionStore)
                .saveTurns(
                        eq(AUTH_USER.userId()),
                        eq("sess-1"),
                        eq(List.of(ChatTurn.user("问题"), ChatTurn.assistant("半截回答"))));
        assertThat(meterRegistry.counter("easyorange.ai.chat.stream.aborted").count())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("流式供应商故障 -> 有 stale 旧回答按固定块回放并标 degraded（与非流式同一兜底口径）")
    void stream_staleFallback_replaysOldAnswer() {
        when(semanticCache.embedQuery(anyString())).thenReturn(List.of());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(List.of(), List.of(), List.of(), ToolLoopOutcome.FINISHED, 1, List.of()));
        when(modelCaller.callTextStream(any(), any(), anyList(), any())).thenReturn("旧回答");

        // 先流式成功一次（写入 stale），再让生成故障 -> 回放旧回答而不是 error
        chatService.streamAnswer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId(), noopHandler());
        when(modelCaller.callTextStream(any(), any(), anyList(), any())).thenThrow(new RuntimeException("供应商超时"));

        List<String> events = new ArrayList<>();
        chatService.streamAnswer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {}

            @Override
            public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

            @Override
            public void onToken(String token) {
                events.add("token:" + token);
            }

            @Override
            public void onDegraded() {
                events.add("degraded");
            }

            @Override
            public void onSources(List<ChatSource> sources) {
                events.add("sources");
            }

            @Override
            public void onDone(String fullAnswer) {
                events.add("done:" + fullAnswer);
            }

            @Override
            public void onError(String message) {
                events.add("error:" + message);
            }
        });

        // stale 复用必须先声明降级再回放：流式没有返回值通道，这个事件是 UI 唯一能区分「旧回答」的地方
        assertThat(events.getFirst()).isEqualTo("degraded");
        assertThat(events).containsOnlyOnce("degraded");
        assertThat(events.getLast()).isEqualTo("done:旧回答");
        assertThat(events).noneMatch(e -> e.startsWith("error"));
        assertThat(meterRegistry
                        .counter("easyorange.ai.chat.degraded", "reason", "stale")
                        .count())
                .isEqualTo(1.0);
        assertThat(meterRegistry
                        .counter("easyorange.ai.chat.degraded", "reason", "unavailable")
                        .count())
                .isZero();
    }

    @Test
    @DisplayName("流式空回答（业务异常）-> 不进 stale 兜底直接 error（与非流式「业务异常照旧上抛」同一分野）")
    void stream_businessFailure_skipsStale() {
        when(semanticCache.embedQuery(anyString())).thenReturn(List.of());
        when(toolCallLoop.run(any()))
                .thenReturn(new Result(List.of(), List.of(), List.of(), ToolLoopOutcome.FINISHED, 1, List.of()));
        // stale 有存货（非流式先成功一次写入），但本次故障是业务异常 —— 不回放
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("旧回答");
        chatService.answer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId());
        when(modelCaller.callTextStream(any(), any(), anyList(), any())).thenReturn("");

        AtomicReference<String> error = new AtomicReference<>();
        chatService.streamAnswer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {}

            @Override
            public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

            @Override
            public void onToken(String token) {}

            @Override
            public void onSources(List<ChatSource> sources) {}

            @Override
            public void onDone(String fullAnswer) {}

            @Override
            public void onError(String message) {
                error.set(message);
            }
        });

        assertThat(error.get()).isEqualTo(ChatAnswer.UNAVAILABLE_TEXT);
        assertThat(meterRegistry
                        .counter("easyorange.ai.chat.degraded", "reason", "stale")
                        .count())
                .isZero();
        assertThat(meterRegistry
                        .counter("easyorange.ai.chat.degraded", "reason", "unavailable")
                        .count())
                .isEqualTo(1.0);
    }

    /** 全回调空实现的桩 handler：不关心事件的用例复用。 */
    private ChatStreamHandler noopHandler() {
        return new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {}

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
        };
    }

    @Test
    @DisplayName("空问题 -> onError 提示")
    void stream_blankQuestion() {
        AtomicReference<String> error = new AtomicReference<>();
        chatService.streamAnswer(new ChatRequest("  ", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {}

            @Override
            public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

            @Override
            public void onToken(String token) {}

            @Override
            public void onSources(List<ChatSource> sources) {}

            @Override
            public void onDone(String fullAnswer) {}

            @Override
            public void onError(String message) {
                error.set(message);
            }
        });

        assertThat(error.get()).contains("问题");
    }

    @Test
    @DisplayName("LLM 故障且有缓存旧回答 -> 降级返回旧结果并标记 degraded")
    void answer_llmFailureFallsBackToStale() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList()))
                .thenReturn("正常回答")
                .thenThrow(new RuntimeException("DeepSeek 超时"));

        ChatAnswer first = chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId());
        ChatAnswer degraded = chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId());

        assertThat(first.answer()).isEqualTo("正常回答");
        assertThat(first.degraded()).isFalse();
        assertThat(degraded.answer()).isEqualTo("正常回答");
        assertThat(degraded.degraded()).isTrue();
        verify(modelCaller, times(2)).callText(any(), any(), anyList());
    }

    @Test
    @DisplayName("stale 降级 -> sessionId 换成本次请求的，不带出旧会话的 id")
    void answer_staleFallbackUsesCurrentSessionId() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList()))
                .thenReturn("正常回答")
                .thenThrow(new RuntimeException("DeepSeek 超时"));

        chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId());
        ChatAnswer degraded = chatService.answer(new ChatRequest("怎么退款？", "sess-2", false), AUTH_USER.userId());

        assertThat(degraded.answer()).isEqualTo("正常回答");
        assertThat(degraded.degraded()).isTrue();
        assertThat(degraded.sessionId()).isEqualTo("sess-2");
    }

    @Test
    @DisplayName("LLM 故障且无缓存 -> 返回降级文案 + degraded 标记（不抛异常，避免落 500）")
    void answer_llmFailureWithoutStaleDegrades() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList())).thenThrow(new RuntimeException("DeepSeek 超时"));

        ChatAnswer answer = chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId());

        assertThat(answer.answer()).isEqualTo(ChatAnswer.UNAVAILABLE_TEXT);
        assertThat(answer.sources()).isEmpty();
        assertThat(answer.sessionId()).isEqualTo("sess-1");
        assertThat(answer.degraded()).isTrue();
    }

    @Test
    @DisplayName("端到端延迟只统计成功轮 —— 失败轮不进 p95（指标口径与字段注释一致）")
    void answer_turnTimerRecordsSuccessOnly() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList())).thenReturn("回答").thenThrow(new RuntimeException("供应商超时"));

        chatService.answer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId());
        chatService.answer(new ChatRequest("问题", "sess-2", false), AUTH_USER.userId());

        assertThat(meterRegistry.get("easyorange.ai.chat.turn.duration").timer().count())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("业务异常（如预算超限）-> 照常上抛，不伪装成降级回答")
    void answer_businessExceptionPropagates() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(modelCaller.callText(any(), any(), anyList())).thenThrow(BusinessException.of("AI 调用预算已用尽"));

        Assertions.assertThatThrownBy(
                        () -> chatService.answer(new ChatRequest("怎么退款？", "sess-1", false), AUTH_USER.userId()))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 调用预算已用尽");
    }

    @Test
    @DisplayName("regenerate 成功回答同样写入降级缓存（后续故障可兜底）")
    void answer_regenerateWritesStaleCache() {
        when(modelCaller.callText(any(), any(), anyList()))
                .thenReturn("新鲜回答")
                .thenThrow(new RuntimeException("DeepSeek 超时"));

        ChatAnswer first = chatService.answer(new ChatRequest("问题", "sess-1", true), AUTH_USER.userId());
        ChatAnswer degraded = chatService.answer(new ChatRequest("问题", "sess-1", true), AUTH_USER.userId());

        assertThat(first.answer()).isEqualTo("新鲜回答");
        assertThat(degraded.answer()).isEqualTo("新鲜回答");
        assertThat(degraded.degraded()).isTrue();
    }

    @Test
    @DisplayName("历史记忆注入 -> 按角色分发为历史消息，不压平进当前 user 消息")
    void answer_injectsHistory() {
        when(semanticCache.embedQuery(anyString())).thenReturn(QUERY_EMBEDDING);
        when(semanticCache.lookUp(any(), any(), anyString(), anyList(), any())).thenReturn(Optional.empty());
        when(sessionStore.loadRecent(AUTH_USER.userId(), "sess-1"))
                .thenReturn(List.of(ChatTurn.user("上一轮问题"), ChatTurn.assistant("上一轮回答")));
        when(modelCaller.callText(any(), any(), anyList())).thenAnswer(invocation -> {
            List<Message> messages = invocation.getArgument(2);
            assertThat(messages).hasSize(4);
            assertThat(messages.getFirst().getMessageType()).isEqualTo(MessageType.SYSTEM);
            assertThat(messages.get(1).getMessageType()).isEqualTo(MessageType.USER);
            assertThat(messages.get(1).getText()).isEqualTo("上一轮问题");
            assertThat(messages.get(2).getMessageType()).isEqualTo(MessageType.ASSISTANT);
            assertThat(messages.get(2).getText()).isEqualTo("上一轮回答");
            // 历史不进当前 user 消息：前缀稳定才命中供应商上下文缓存（重复前缀按折扣计价）
            assertThat(messages.get(3).getText()).contains("<user_question>").contains("继续");
            assertThat(messages.get(3).getText()).doesNotContain("上一轮问题");
            return "记住了";
        });

        ChatAnswer answer = chatService.answer(new ChatRequest("继续", "sess-1", false), AUTH_USER.userId());

        assertThat(answer.answer()).isEqualTo("记住了");
    }

    /** 锁端口可替换装配 —— 常规用例直通，busy 用例注入「等待超时」桩。 */
    private ChatAppService newChatService(DistributedLockPort lockPort) {
        ChatMetrics metrics = new ChatMetrics(meterRegistry);
        // 真实实例：默认预算 2000 token，测试历史远小于预算，行为等同直通
        ChatTurnGenerator generator = new ChatTurnGenerator(
                chatModel,
                promptRegistry,
                modelCaller,
                sessionStore,
                preferenceRepository,
                toolCallLoop,
                new ChatContextTrimmer(aiProperties, metrics),
                metrics);
        return new ChatAppService(
                new ChatAnswerCache(semanticCache, staleCache, meterRegistry),
                generator,
                budgetGuard,
                lockPort,
                aiProperties,
                metrics);
    }

    private static DistributedLockPort lockTimeoutPort() {
        return new DistributedLockPort() {
            @Override
            public <T> T executeWithLocks(List<String> lockKeys, long waitTimeoutSeconds, LockOperation<T> operation) {
                throw new LockAcquisitionException("无法在 " + waitTimeoutSeconds + " 秒内获取分布式锁: " + lockKeys);
            }
        };
    }

    @Test
    @DisplayName("同会话锁等待超时 -> 非流式返回会话忙提示（业务冲突，不伪装成模型降级）")
    void answer_whenLockTimeout_returnsBusyNotice() {
        chatService = newChatService(lockTimeoutPort());

        ChatAnswer answer = chatService.answer(new ChatRequest("继续", "sess-1", false), AUTH_USER.userId());

        assertThat(answer.answer()).isEqualTo("上一条消息还在处理中，请稍候再试");
        assertThat(meterRegistry.counter("easyorange.ai.chat.session.busy").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("同会话锁等待超时 -> 流式走 error 事件")
    void stream_whenLockTimeout_reportsError() {
        chatService = newChatService(lockTimeoutPort());

        AtomicReference<String> error = new AtomicReference<>();
        chatService.streamAnswer(new ChatRequest("问题", "sess-1", false), AUTH_USER.userId(), new ChatStreamHandler() {
            @Override
            public void onStep(ToolCallStepView step) {}

            @Override
            public void onLoopOutcome(ToolLoopOutcomeView outcome) {}

            @Override
            public void onToken(String token) {}

            @Override
            public void onSources(List<ChatSource> sources) {}

            @Override
            public void onDone(String fullAnswer) {}

            @Override
            public void onError(String message) {
                error.set(message);
            }
        });

        assertThat(error.get()).isEqualTo("上一条消息还在处理中，请稍候再试");
    }

    /** 只关心「循环收到什么身份」的用例用的空回调 —— 事件内容在各自用例里断言。 */
    private static final class StreamHandlerStub implements ChatStreamHandler {
        @Override
        public void onStep(ToolCallStepView step) {}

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
