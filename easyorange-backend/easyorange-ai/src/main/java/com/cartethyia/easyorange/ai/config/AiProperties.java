package com.cartethyia.easyorange.ai.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * AI 模块全部可调项的绑定点（前缀 {@code easyorange.ai}），取值语义就近写在各槽位 record 上。
 * <p>
 * 默认值三层：application.yaml 是唯一主源；{@code @DefaultValue} 兜「部分键缺失」，紧凑构造器兜
 * 「整段缺失」——空属性源不会实例化嵌套 record（实测绑成 null），不补则裸绑测试直接拿到空值。
 * 同一数值因此在 yaml 与代码里各存一份，失同步不报错（症状是「单测全绿、起服行为不同」）；
 * 高代价字段（dimensions ↔ 两份 ES 映射）另有一致性测试哨兵，不靠注释自觉。
 * <p>
 * 嵌套约束经 {@code @Valid} 级联、只挂给带约束的槽位；{@code @Validated} 让非法值在绑定期即失败。
 */
@Validated
@ConfigurationProperties(prefix = "easyorange.ai")
public record AiProperties(
        Text text,
        Vision vision,
        Judge judge,
        @Valid Embedding embedding,
        StaleCache staleCache,
        RateLimit rateLimit,
        Budget budget,
        Routing routing,
        @Valid SemanticCache semanticCache,
        @Valid ToolLoop toolLoop,
        @Valid Chat chat,
        Stream stream,
        @Valid Listing listing,
        @Valid Resilience resilience) {

    public AiProperties {
        // 属性源整段缺失时的兜底 —— 数值须与 application.yaml 保持同步
        if (text == null) {
            text = new Text(null, "https://api.deepseek.com", "deepseek-chat", "", 30000);
        }
        if (vision == null) {
            vision = new Vision(null, "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-vl-max", 60000);
        }
        if (judge == null) {
            judge = new Judge(null, "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus", 60000);
        }
        if (embedding == null) {
            embedding = new Embedding(
                    null, "https://dashscope.aliyuncs.com/compatible-mode/v1", "text-embedding-v3", 1024, 30000);
        }
        if (staleCache == null) {
            staleCache = new StaleCache(5000, 24);
        }
        if (rateLimit == null) {
            rateLimit = new RateLimit(true, true);
        }
        if (budget == null) {
            budget = new Budget(true, Map.of());
        }
        if (routing == null) {
            routing = new Routing("chatModel", Map.of(), "");
        }
        if (semanticCache == null) {
            semanticCache = new SemanticCache(true, 0.92, 200, 24);
        }
        if (toolLoop == null) {
            toolLoop = new ToolLoop(7);
        }
        if (chat == null) {
            chat = new Chat(24, 6, 2000, 30);
        }
        if (stream == null) {
            stream = new Stream(120000);
        }
        if (listing == null) {
            listing = new Listing(List.of(), 10000, 1280, 3);
        }
        if (resilience == null) {
            resilience = new Resilience(true, 5, 30, 1);
        }
        // 锁等待最多吃掉一半流预算：等待与执行串行，两者之和必须落进同一个预算。等满一条 62s 的富轨迹再加
        // 自身执行必然超时，所以等待上限只覆盖普通轮次的排队（22~28s），超时按业务提示返回。
        if (chat.sessionLockWaitSeconds() * 2000L > stream.timeoutMs()) {
            throw new IllegalArgumentException("easyorange.ai.stream.timeout-ms(" + stream.timeoutMs()
                    + ") 必须不小于两倍的 chat.session-lock-wait-seconds(" + chat.sessionLockWaitSeconds() + "s)");
        }
        // 循环降级后还要有一次完整生成：流预算必须大于生成槽位的单次超时，否则「先降级再生成」也没时间
        if (stream.timeoutMs() <= text.timeout()) {
            throw new IllegalArgumentException("easyorange.ai.stream.timeout-ms(" + stream.timeoutMs()
                    + ") 必须大于 easyorange.ai.text.timeout(" + text.timeout() + "ms)");
        }
        if (stream.timeoutMs() <= vision.timeout()) {
            throw new IllegalArgumentException("easyorange.ai.stream.timeout-ms(" + stream.timeoutMs()
                    + ") 必须大于 easyorange.ai.vision.timeout(" + vision.timeout() + "ms)");
        }
    }

    /**
     * 文本生成模型配置 — 供应商无关，槽位按职责命名而非按厂商：厂商只作为 base-url / model 两个值存在，
     * 写进键名会让「键名是 deepseek、实际跑百炼」在排查时无法一眼看出（兜底值仍是 DeepSeek 官方端点，
     * 不带任何环境变量可直接跑通）。本槽不另设 {@code @DefaultValue}（测试不按单键覆盖它），
     * 端点 / 模型 / 超时在代码里只有构造器兜底这一处。
     *
     * @param routerModel 工具决策专用模型，留空与 {@code model} 同模型；分槽理由见 {@link ModelConfig#decisionChatModel}
     */
    public record Text(String apiKey, String baseUrl, String model, String routerModel, int timeout) {}

    /** 视觉理解模型配置 — 同 {@link Text}，槽位命名只表职责。 */
    public record Vision(String apiKey, String baseUrl, String model, int timeout) {}

    /**
     * 评审模型配置（LLM-as-Judge）— 生成默认 DeepSeek、评审默认百炼 qwen；apiKey 缺省借视觉槽的
     * DashScope key（yaml 占位符兜底），要独立计费时另设。分家族理由见 {@link ModelConfig#judgeChatModel}。
     */
    public record Judge(String apiKey, String baseUrl, String model, int timeout) {}

    /**
     * Embedding 模型配置 — {@code dimensions} 必须与 ES 索引 {@code dense_vector} 映射维度一致，否则
     * 语义检索 kNN 查询维度不匹配；{@code @Min} 只在绑定期拦非正数，与两份映射的对齐另有一致性测试兜底。
     */
    public record Embedding(
            String apiKey,
            String baseUrl,
            String model,
            @Min(1) int dimensions,
            int timeout) {}

    /** LLM 故障降级缓存（本地 Caffeine）— 成功回答写入，LLM 调用失败时返回旧结果兜底。 */
    public record StaleCache(
            @DefaultValue("5000") int maxSize,
            @DefaultValue("24") int expireHours) {}

    /** AI 接口限流配置 — enabled 控拦截器注册；failOpen 是 Redis 故障时的闸门：放行（默认）还是上抛。 */
    public record RateLimit(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("true") boolean failOpen) {}

    /**
     * Token 预算治理配置 — 每场景限单次调用 token 上限 + 日预算上限；场景键与
     * {@link com.cartethyia.easyorange.ai.domain.enums.ModelCallScope#budgetScenario()} 同源，yaml 缺场景时回退
     * 注解 {@code @TokenBudget} 的默认值（两侧字面量的一致性由 TokenBudgetScenarioContractTest 反射钉住）。
     */
    public record Budget(@DefaultValue("true") boolean enabled, Map<String, ScenarioBudget> scenarios) {

        public Budget {
            scenarios = Map.copyOf(scenarios == null ? Map.of() : scenarios);
        }

        /** 场景不存在返回 null——调用方应回退到注解默认值。 */
        public ScenarioBudget resolve(String scenario) {
            return scenarios.get(scenario);
        }

        /**
         * 单场景上限 —— 0 的语义是「关」不是「耗尽」：{@code dailyTokenLimit <= 0} 表示不限日，
         * {@code maxTokensPerCall = 0} 表示不设供应商侧 max_tokens；判定式单点在
         * {@link com.cartethyia.easyorange.ai.domain.model.TokenBudgetPolicy#exhausted}。
         *
         * @param dailyTokenLimitPerUser 单用户日限（0 = 不限额）；与全局日限同时判，防单个用户吃穿场景预算
         */
        public record ScenarioBudget(
                @DefaultValue("2000") int maxTokensPerCall,
                @DefaultValue("500000") int dailyTokenLimit,
                @DefaultValue("0") int dailyTokenLimitPerUser) {}
    }

    /**
     * 模型路由配置 — 键为模型角色名（常量定义见
     * {@link com.cartethyia.easyorange.ai.application.support.ModelRouter}），值为 Spring bean 名；未配置的角色回退
     * {@code defaultModel}，换模型只改配置代码零改动，judge 指向独立评审模型即可消除自评偏差。
     *
     * @param fallbackModel 主模型熔断 / 持续失败时的备用 bean 名（留空 = 不启用主备切换）；只对生成链路生效，
     *     Judge 与决策不换模型，避免「评审员/路由器被悄悄替换」
     */
    public record Routing(
            @DefaultValue("chatModel") String defaultModel,
            Map<String, String> roles,
            @DefaultValue("") String fallbackModel) {

        public Routing {
            roles = Map.copyOf(roles == null ? Map.of() : roles);
            fallbackModel = fallbackModel == null ? "" : fallbackModel;
        }
    }

    /**
     * 语义缓存配置 — Embedding 相似度命中即复用历史回答（按用户分桶，相同意图不再重复调 LLM）。
     *
     * @param maxEntries 每个用户 × scope 桶的条目上限：命中判定要全量拉回 Redis Hash 逐条算余弦（单条 ≈ 向量
     *     5.5KB + 序列化响应，500 条 ≈ 每次拉回 3MB+），直接决定未命中时的查询开销；更大容量应换
     *     ES kNN 向量索引而不是继续加大 Hash
     */
    public record SemanticCache(
            @DefaultValue("true") boolean enabled,

            @DecimalMin("0.0") @DecimalMax("1.0") @DefaultValue("0.92")
            double similarityThreshold,

            @DefaultValue("200") int maxEntries,
            @DefaultValue("24") int ttlHours) {}

    /**
     * 多步工具循环的公共上限 — 循环机制与三口径降级都在 {@link
     * com.cartethyia.easyorange.ai.application.toolcall.ToolLoopKernel}，上限随之共用；两条链路的差异只在
     * {@code Spec} 注入，不按链路再分叉（发布典型 4 步、买家 4~5 步，7 覆盖两者，多出的余量只在模型不收敛时消耗）。
     * <p>
     * 7 是临时标定值：典型轨迹 4~5 轮（含 finish），校准规则 = {@code ceil(p99(轮数)) + 2}（一轮 finish、一轮换词），
     * 样本 ≥ 200 且 {@code step_limit} 占比 &lt; 5% 视为达标。这个数还被另外两个上限默默引用——实测 7 轮富轨迹
     * 62s（单轮约 9s），{@code @Max(10)} ≈ 89s 已接近流预算扣掉锁等待后的执行窗口；改上限必须重算
     * {@code stream.timeout-ms} 与 {@code chat.session-lock-wait-seconds}。
     *
     * @param maxRounds 单次循环上限（含 finish 轮）：典型轨迹 search → 计算/详情 → remember
     *     → finish 需 4~5 步，取 7 留一轮换词 / 多意图追问的余量——上限过紧会逼富轨迹中途强制收敛
     */
    public record ToolLoop(
            @Min(1) @Max(10) @DefaultValue("7") int maxRounds) {}

    /**
     * 多轮对话记忆配置 — Redis 会话窗口（短期记忆）+ 历史注入预算 + 同会话串行锁。
     *
     * @param maxHistoryTokens 历史注入 prompt 的 token 预算（估算口径见
     *     {@link com.cartethyia.easyorange.ai.domain.model.TokenEstimator}），轮数窗口之上的第二道裁剪；&lt;=0
     *     关闭。超限只裁历史、不影响生成（生成侧由 maxTokensPerCall 兜底）
     * @param sessionLockWaitSeconds 同会话串行锁的获取等待上限（秒）：同会话 load→loop→save 非原子，
     *     并发请求会互相串写历史；上限只覆盖普通轮次的排队（22~28s），不覆盖整条富轨迹——等满一条 62s 的
     *     富轨迹再加自身执行必然撞流预算。超时按「会话处理中」业务提示返回，比拖到流超时更早也更可解释
     */
    public record Chat(
            @DefaultValue("24") int sessionTtlHours,
            @DefaultValue("6") int historyLimit,
            @DefaultValue("2000") int maxHistoryTokens,
            @DefaultValue("30") int sessionLockWaitSeconds) {}

    /**
     * 流式响应总预算（毫秒）— 一条流式回答从开流到收尾的硬上限，三个消费方同源：两个 SSE 端点的 emitter
     * 超时（{@code ChatController} / {@code ListingController}）、流式异步客户端的 callTimeout（{@code
     * ModelConfig}——callTimeout 覆盖整条流的读取，取流总预算而非槽位单次超时，否则长回答会在读取中途被掐；
     * 非流式调用的超时由各槽位 {@code timeout} 经 sync 客户端承担）。三条联合约束在构造器里校验：锁等待最多占
     * 一半预算、且必须给生成槽位留出一次完整调用——循环降级后还能把观察写成答案。
     */
    public record Stream(@DefaultValue("120000") long timeoutMs) {}

    /**
     * 发布链路配置（工具循环上限见 {@link ToolLoop}）。
     *
     * @param allowedImageHosts 取图主机白名单（精确匹配主机名，大小写不敏感）——命中的主机跳过内网地址
     *     校验，默认空只放行公网；自建图床落内网才需要开，也是本地 HttpServer 用例能跑通真实下载路径的唯一入口
     * @param imageDownloadTimeoutMs 服务端取图转 data URL 的单次下载超时，超时整体按「识别失败」降级
     * @param maxImageEdgePx 进模型前缩放的最长边像素；原图直传会把 9 张图的请求体推到几十 MB，拖高首 token 延迟
     * @param clueMaxImages 线索识别喂给视觉模型的图片张数上限 —— 线索只要品名 / 品类 / 成色，不必付满 9 张的
     *     input token；最终生成仍用全部原图
     */
    public record Listing(
            List<String> allowedImageHosts,
            @Min(1) @DefaultValue("10000") long imageDownloadTimeoutMs,
            @Min(256) @DefaultValue("1280") int maxImageEdgePx,
            @Min(1) @DefaultValue("3") int clueMaxImages) {

        public Listing {
            allowedImageHosts = allowedImageHosts == null ? List.of() : List.copyOf(allowedImageHosts);
        }
    }

    /**
     * 模型调用熔断 — 供应商故障时快速失败，不再让每个请求打满超时；半开探测恢复。
     * <p>
     * 只统计供应商侧失败（超时 / 5xx / 连接异常），业务异常不计入；阈值是连续失败数而非滑动窗口
     * （ponytail: 连续失败阈值，流量上来后要更细的失败率窗口再换）。
     */
    public record Resilience(
            @DefaultValue("true") boolean enabled,
            @Min(1) @DefaultValue("5") int failureThreshold,
            @Min(1) @DefaultValue("30") int openSeconds,
            @Min(1) @DefaultValue("1") int halfOpenProbes) {}
}
