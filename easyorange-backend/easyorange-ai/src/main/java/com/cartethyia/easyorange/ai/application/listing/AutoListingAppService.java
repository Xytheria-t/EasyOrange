package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.dto.AutoListingResult;
import com.cartethyia.easyorange.ai.application.support.AiMdcContext;
import com.cartethyia.easyorange.ai.application.support.ModelCaller;
import com.cartethyia.easyorange.ai.application.support.ModelRouter;
import com.cartethyia.easyorange.ai.application.support.TokenBudgetGuard;
import com.cartethyia.easyorange.ai.application.toolcall.ParsedToolCall;
import com.cartethyia.easyorange.ai.application.toolcall.RoundDecider;
import com.cartethyia.easyorange.ai.application.toolcall.ToolCallDecider;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopKernel;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.annotation.TokenBudget;
import com.cartethyia.easyorange.ai.domain.enums.AiResultCode;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import com.cartethyia.easyorange.ai.domain.port.CategoryCatalogPort;
import com.cartethyia.easyorange.ai.domain.port.ChatStreamHandler;
import com.cartethyia.easyorange.ai.domain.port.PromptRegistryPort;
import com.cartethyia.easyorange.common.exception.BusinessException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.stereotype.Service;

/**
 * 发布助手 — 卖家侧的自治链路：视觉预识别 → 多步工具循环（查禁售 / 召回同类 / 行情定价）→ 生成上架表单。
 * <p>
 * 为什么这里是循环而买家侧找货可以「一次检索定结果」：发布每一步的输入依赖上一步的输出——品名决定查什么
 * 禁售规则、品类决定召回什么同类、行情统计必须在召回之后。编排内核与买家侧共用（{@link ToolLoopKernel}），
 * 注入的只有首轮上下文与降级口径。
 * <p>
 * 图片进轮：决策轮是纯文本快模型，图片先经一次多模态调用转成结构化线索（{@link ImageClues}）进首轮上下文；
 * 最终生成带原图调视觉模型——「只写图片中可见的内容」靠看真图，不吃二手转述；卖家备注补型号 / 维修史 /
 * 配件 / 心理价，同时是线索识别失败时的降级依据。
 * <p>
 * 失败口径：无备注时识别 / 生成失败显式报错（{@link AiResultCode#AI_UNAVAILABLE}）；有备注时线索识别失败降级为纯文本，视觉生成失败且已有线索 / 备注时再换文本模型退一步，两步都不成才报错。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AutoListingAppService {

    private static final String GENERATOR_PROMPT = "auto_listing";
    private static final String CLUE_PROMPT = "auto_listing_image_clues";

    private static final String CLUE_REQUEST_TEXT = "识别图片中的待售物品，返回结构化线索。";

    /** 与 {@code @TokenBudget(scenario = "auto_listing")} 共用同一个值：注解直接引用，循环中途的预算判定兜到同一组值。 */
    static final int ANNOTATION_MAX_TOKENS_PER_CALL = 3000;

    static final int ANNOTATION_DAILY_TOKEN_LIMIT = 500_000;

    private final PromptRegistryPort promptRegistry;
    private final ModelCaller modelCaller;
    private final CategoryCatalogPort categoryCatalogPort;
    private final VisionImageLoader visionImageLoader;
    private final ToolLoopKernel loopKernel;
    private final ListingToolsFactory toolsFactory;
    private final ToolCallDecider decider;
    private final TokenBudgetGuard tokenBudgetGuard;
    private final AiProperties aiProperties;
    private final ListingLoopMetrics metrics;

    /**
     * 拍照识别全链路 — {@code handler} 非空时逐步推送工具步事件（SSE 可视化）；流式路径的预算前置靠本注解的
     * 切面检查：预算异常在代理边界抛出，由流式 Controller 转 error 事件。
     */
    @TokenBudget(
            scenario = "auto_listing",
            maxTokensPerCall = ANNOTATION_MAX_TOKENS_PER_CALL,
            dailyTokenLimit = ANNOTATION_DAILY_TOKEN_LIMIT)
    public AutoListingResult generateListing(
            List<String> imageUrls,
            @Nullable String sellerNote,
            @Nullable String attributedUserId,
            @Nullable ChatStreamHandler handler) {
        try (var ignored = AiMdcContext.open(attributedUserId, null)) {
            return generateListingInContext(imageUrls, sellerNote, attributedUserId, handler);
        }
    }

    private AutoListingResult generateListingInContext(
            List<String> imageUrls,
            @Nullable String sellerNote,
            @Nullable String attributedUserId,
            @Nullable ChatStreamHandler handler) {
        // 模板缺失是部署期配置错误，require 在最前：静默报「AI 暂时不可用」会藏起「prompt 没打进包」
        String cluePrompt = promptRegistry.require(CLUE_PROMPT);
        String generatorPrompt = promptRegistry.require(GENERATOR_PROMPT);
        // 截止从请求进入起算（含视觉预识别）：循环再长也要给带图生成留出一次完整调用
        long deadlineNanos = loopDeadlineNanos(handler);
        // 类目清单一次请求取一次：决策上下文、生成上下文与净化校验必须是同一份快照
        List<String> categories = availableCategories();

        List<String> dataUrls = List.of();
        ImageClues clues = null;
        try {
            // 供应商抓不到 localhost/相对地址，图先经 loader 转 data URL 再进模型调用
            dataUrls = visionImageLoader.toDataUrls(imageUrls);
            clues = recognizeClues(cluePrompt, dataUrls);
        } catch (ChatStreamAbortedException e) {
            throw e;
        } catch (Exception e) {
            if (isBlank(sellerNote)) {
                log.error("action=auto_listing_clue_failed, images={}", imageUrls.size(), e);
                throw BusinessException.of(AiResultCode.AI_UNAVAILABLE);
            }
            // 有备注就不把整单打死：图片/视觉不可用时退化成纯文本链路，仍产出可编辑表单
            log.warn("action=auto_listing_clue_degraded, images={}, reason={}", imageUrls.size(), e.getMessage());
        }

        ListingLoopResult loop =
                runToolLoop(clues, sellerNote, null, attributedUserId, handler, categories, deadlineNanos);
        return generateListing(generatorPrompt, loop, clues, dataUrls, sellerNote, categories);
    }

    /**
     * 只跑工具循环不生成 — 路由评估（金标准集 listing 用例）与生成解耦的入口，与买家侧「路由线只跑循环」同一
     * 口径；评估无图片：{@code sellerNote} 承载卖家线索文本，{@code clues} 传 null。
     */
    public ListingLoopResult runToolLoop(
            @Nullable ImageClues clues,
            @Nullable String sellerNote,
            @Nullable String sessionId,
            @Nullable String attributedUserId,
            @Nullable ChatStreamHandler handler) {
        return runToolLoop(
                clues, sellerNote, sessionId, attributedUserId, handler, availableCategories(), Long.MAX_VALUE);
    }

    private ListingLoopResult runToolLoop(
            @Nullable ImageClues clues,
            @Nullable String sellerNote,
            @Nullable String sessionId,
            @Nullable String attributedUserId,
            @Nullable ChatStreamHandler handler,
            List<String> categories,
            long deadlineNanos) {
        try (var ignored = AiMdcContext.open(attributedUserId, sessionId)) {
            ListingTools tools = toolsFactory.create();
            var spec = ToolLoopKernel.Spec.builder()
                    .systemPrompt(promptRegistry.require("auto_listing_tool_system"))
                    .firstUserMessage(ListingPromptAssembler.firstDecisionMessage(clues, sellerNote, categories))
                    .toolCallbacks(List.of(ToolCallbacks.from(tools)))
                    .maxRounds(aiProperties.toolLoop().maxRounds())
                    .roundDecider(roundDecider())
                    .budgetExhausted(this::listingBudgetExhausted)
                    .deadlineExceeded(() -> deadlineExceeded(deadlineNanos))
                    // 决策失败不补检索：发布链路的失败态就是「行情缺失 → price 置 null 留卖家」，
                    // 强塞一次猜测关键词的检索只会给生成喂噪声
                    .decisionFailedFallback(() -> {})
                    .sessionId(sessionId)
                    .userId(attributedUserId)
                    .streamHandler(handler)
                    .listener(metrics)
                    .build();
            ToolLoopKernel.Result result = loopKernel.run(spec);
            return new ListingLoopResult(
                    tools.knowledgeHits(),
                    tools.productHits(),
                    tools.marketStats(),
                    result.outcome(),
                    result.rounds(),
                    result.toolPath());
        }
    }

    /**
     * 流式发布的循环截止 — 总流预算扣掉一次带图生成（vision 槽位超时），视觉预识别与循环共享剩下的部分。
     * 非流式没有外层预算可继承（HTTP / 客户端超时各自承担），不设截止。
     */
    private long loopDeadlineNanos(@Nullable ChatStreamHandler handler) {
        if (handler == null) {
            return Long.MAX_VALUE;
        }
        long loopBudgetMs =
                aiProperties.stream().timeoutMs() - aiProperties.vision().timeout();
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(loopBudgetMs);
    }

    /** {@code Long.MAX_VALUE} 是「不限」哨兵：nanoTime 可以取负，不能拿 0 当未设置。 */
    private static boolean deadlineExceeded(long deadlineNanos) {
        return deadlineNanos != Long.MAX_VALUE && System.nanoTime() > deadlineNanos;
    }

    /**
     * 视觉预识别 — 循环前的一次多模态调用，产出决策轮线索；识别不出即显式失败，不给半张表。只喂前
     * {@code clue-max-images} 张：线索是粗结构，不值得为全部原图付 input token。
     */
    private ImageClues recognizeClues(String cluePrompt, List<String> dataUrls) {
        List<String> clueImages =
                dataUrls.stream().limit(aiProperties.listing().clueMaxImages()).toList();
        return modelCaller
                .callJsonWithImages(
                        ModelRouter.ROLE_VISION,
                        ModelCallScope.AUTO_LISTING,
                        cluePrompt,
                        CLUE_REQUEST_TEXT,
                        clueImages,
                        ImageClues.class)
                .orElseThrow(() -> BusinessException.of(AiResultCode.AI_UNAVAILABLE));
    }

    /**
     * 生成上架表单 — 有图带原图调视觉模型；取图失败时直接走文本模型（没有图就不占视觉模型）。视觉生成失败
     * 且手里还有线索或备注时换文本模型退一步再生成一次，仍失败才报错。
     */
    private AutoListingResult generateListing(
            String generatorPrompt,
            ListingLoopResult loop,
            @Nullable ImageClues clues,
            List<String> dataUrls,
            @Nullable String sellerNote,
            List<String> categories) {
        // 工具按类目聚合失败时退回召回样本；prompt 与价格兜底共用这一份统计
        PriceStats priceStats = loop.marketStats() != null
                ? loop.marketStats()
                : PriceStats.of(loop.productHits()).orElse(null);
        String userText = ListingPromptAssembler.generatorUserText(
                loop.knowledgeHits(), priceStats, sellerNote, categories, null);
        Optional<AutoListingResult> listing = callGeneration(generatorPrompt, userText, dataUrls);
        boolean imageUsed = !dataUrls.isEmpty() && listing.isPresent();
        if (listing.isEmpty()) {
            // 纯文本路径已经用过文本模型，重跑同一请求没有新信息；只有视觉生成失败才值得换模型再试一次。
            // 进入本分支时 imageUsed 必然已是 false，重试成功也不需要改写
            if (dataUrls.isEmpty() || (clues == null && isBlank(sellerNote))) {
                throw BusinessException.of(AiResultCode.AI_UNAVAILABLE);
            }
            log.warn("action=auto_listing_generate_degraded, images={}, loop={}", dataUrls.size(), loop.outcome());
            String degradedText = ListingPromptAssembler.generatorUserText(
                    loop.knowledgeHits(), priceStats, sellerNote, categories, clues);
            listing = callGeneration(generatorPrompt, degradedText, List.of());
            if (listing.isEmpty()) {
                throw BusinessException.of(AiResultCode.AI_UNAVAILABLE);
            }
        }
        AutoListingResult sanitized = ListingResultSanitizer.sanitize(listing.get(), priceStats, categories, imageUsed);
        // 缺口指标在这里记：净化之后才是真正交付给卖家的价格与合规结论
        metrics.recordGeneration(priceStats, listing.get().price(), sanitized);
        return sanitized;
    }

    /** 生成调用的统一失败口径：供应商故障与空输出同归 empty，由调用方决定是否还能退一步。 */
    private Optional<AutoListingResult> callGeneration(String generatorPrompt, String userText, List<String> dataUrls) {
        try {
            Optional<AutoListingResult> listing = dataUrls.isEmpty()
                    ? modelCaller.callJson(
                            ModelRouter.ROLE_TEXT,
                            ModelCallScope.AUTO_LISTING,
                            generatorPrompt,
                            userText,
                            AutoListingResult.class)
                    : modelCaller.callJsonWithImages(
                            ModelRouter.ROLE_VISION,
                            ModelCallScope.AUTO_LISTING,
                            generatorPrompt,
                            userText,
                            dataUrls,
                            AutoListingResult.class);
            if (listing.isEmpty()) {
                log.warn("action=auto_listing_empty_output, images={}", dataUrls.size());
            }
            return listing;
        } catch (ChatStreamAbortedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("action=auto_listing_generate_failed, images={}, reason={}", dataUrls.size(), e.getMessage());
            return Optional.empty();
        }
    }

    /** 类目清单现查现用 —— 一次小 SELECT，相对模型调用耗时可忽略；清单改了下次识别即生效，省掉一层缓存失效策略。 */
    private List<String> availableCategories() {
        return categoryCatalogPort.listAvailableCategoryNames();
    }

    /** 决策恒用 decision 快模型（纯路由任务，与 chat 链路同款），记账进 auto_listing 预算——成本归业务链路、模型归职责。 */
    private RoundDecider roundDecider() {
        return (sessionId, messages, callbacks) -> decider.nextSteps(
                sessionId, messages, callbacks, ModelCallScope.AUTO_LISTING, AutoListingAppService::toolInputOf);
    }

    /** 检索类工具取关键词做入参摘要，其余工具无摘要（与买家侧同口径）。 */
    private static String toolInputOf(ParsedToolCall decision) {
        return ListingTools.TOOL_KNOWLEDGE_SEARCH.equals(decision.tool())
                        || ListingTools.TOOL_PRODUCT_SEARCH.equals(decision.tool())
                ? decision.parsedArguments().query()
                : null;
    }

    /** 循环中途的日预算判定 — 解析与判定单点在 {@link TokenBudgetGuard}，这里只给 auto_listing 场景键与兜底常量。 */
    private boolean listingBudgetExhausted() {
        return tokenBudgetGuard.exhausted(
                ModelCallScope.AUTO_LISTING.budgetScenario(),
                ANNOTATION_MAX_TOKENS_PER_CALL,
                ANNOTATION_DAILY_TOKEN_LIMIT);
    }

    private static boolean isBlank(@Nullable String value) {
        return value == null || value.isBlank();
    }
}
