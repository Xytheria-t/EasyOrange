package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.retrieval.KnowledgeRetrievalAppService;
import com.cartethyia.easyorange.ai.application.retrieval.ProductRetrievalAppService;
import com.cartethyia.easyorange.ai.application.support.RetrievalObservations;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import com.cartethyia.easyorange.ai.domain.port.CategoryCatalogPort;
import com.cartethyia.easyorange.ai.domain.port.MarketPriceStatsPort;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 发布链路的工具面 — 5 个工具（规则检索 / 品类召回 / 行情统计 / 类目清单 / 收敛）；每次循环实例化一份，
 * 召回累加器实例独占（与 {@code ChatTools} 同一并发约定）。
 * <p>
 * knowledge_search / product_search / market_price_stats / finish 与买家侧工具面同名同义（检索语义、
 * 观察文案、冗余判据全部同源）：golden-set 的 expected_tools、前端 STEP_LABELS、trace 的工具列三处只认
 * 一份词汇。list_categories 是发布链路独有的第 5 个工具——决策器 prompt 的分类约束锚在它身上。
 * <p>
 * 没有写路径：产出都进最终生成的表单由卖家确认；抛异常 = 该步失败，「查无 / 未命中」返回观察文本。
 */
@SuppressWarnings("unused") // thought 只进工具 schema，方法体不消费
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class ListingTools {

    /** 与 ChatTools 同名常量各写一份（跨能力包不互相引用），字面一致性由 ListingToolsTest 钉住。 */
    public static final String TOOL_KNOWLEDGE_SEARCH = "knowledge_search";

    public static final String TOOL_PRODUCT_SEARCH = "product_search";

    public static final String TOOL_MARKET_PRICE_STATS = "market_price_stats";

    public static final String TOOL_LIST_CATEGORIES = "list_categories";

    public static final String TOOL_FINISH = "finish";

    public static final Set<String> TOOL_NAMES = Set.of(
            TOOL_KNOWLEDGE_SEARCH, TOOL_PRODUCT_SEARCH, TOOL_MARKET_PRICE_STATS, TOOL_LIST_CATEGORIES, TOOL_FINISH);

    private final KnowledgeRetrievalAppService retrievalService;
    private final ProductRetrievalAppService productRetrievalService;
    private final CategoryCatalogPort categoryCatalogPort;
    private final MarketPriceStatsPort priceStatsPort;

    /** 各轮召回物累加器 — 实例独占；读取走只读快照方法，不交出可变引用。 */
    private final List<KnowledgeHit> knowledgeHits = new ArrayList<>();

    private final List<ProductHit> productHits = new ArrayList<>();

    private @Nullable PriceStats marketStats;

    List<KnowledgeHit> knowledgeHits() {
        return List.copyOf(knowledgeHits);
    }

    List<ProductHit> productHits() {
        return List.copyOf(productHits);
    }

    /** 最近一次行情统计 — 生成侧复用同一份数字，避免「决策看到的行情」与「生成写进 prompt 的行情」不一致。 */
    @Nullable
    PriceStats marketStats() {
        return marketStats;
    }

    @Tool(
            name = TOOL_KNOWLEDGE_SEARCH,
            description = "检索平台规则知识库（禁售品类 / 发布限制 / 交易规则）；上架前判断「能不能卖、有什么限制」必须先查这里",
            resultConverter = RetrievalObservations.ObservationTextConverter.class)
    public String searchKnowledge(
            @ToolParam(description = "本步理由，不超过 20 字的中文概括") String thought,
            @ToolParam(description = "检索关键词，3-10 字（品类 + 禁售 / 限制）") String query) {
        List<KnowledgeHit> found = retrievalService.search(query, RetrievalObservations.TOP_K);
        var turn = RetrievalObservations.knowledgeTurn(knowledgeHits, found);
        knowledgeHits.addAll(turn.fresh());
        return turn.observation();
    }

    @Tool(
            name = TOOL_PRODUCT_SEARCH,
            description = "按品类 / 品名召回在售商品，作为定价的同类参照",
            resultConverter = RetrievalObservations.ObservationTextConverter.class)
    public String searchProducts(
            @ToolParam(description = "本步理由，不超过 20 字的中文概括") String thought,
            @ToolParam(description = "检索关键词，3-10 字，保留品类与型号") String query) {
        List<ProductHit> found = productRetrievalService.search(query, RetrievalObservations.TOP_K);
        var turn = RetrievalObservations.productTurn(productHits, found);
        productHits.addAll(turn.fresh());
        return turn.observation();
    }

    /**
     * 行情统计 — 优先按类目查全量在售（总体口径），类目缺省或查不到时退回已召回样本；零模型调用。
     * 与 product_search 解耦：模型拿到类目名即可直接统计，不必先召回一轮。
     */
    @Tool(
            name = TOOL_MARKET_PRICE_STATS,
            description = "统计平台在售同类商品的行情（在售件数 / 均价 / 价格区间），作为建议售价的依据。" + "传入平台类目名可统计该类目全量在售；不传则按此前召回的商品类目推断",
            resultConverter = RetrievalObservations.ObservationTextConverter.class)
    public String summarizeMarketPrice(
            @ToolParam(description = "本步理由，不超过 20 字的中文概括") String thought,
            @ToolParam(description = "平台类目名，取自 list_categories 或图片线索；不传则按已召回商品推断", required = false) @Nullable
                    String categoryName) {
        String category = categoryName == null || categoryName.isBlank() ? dominantCategory() : categoryName.trim();
        Optional<PriceStats> stats = category == null ? Optional.empty() : priceStatsPort.stats(category);
        if (stats.isEmpty()) {
            stats = PriceStats.of(productHits);
        }
        marketStats = stats.orElse(null);
        return stats.map(PriceStats::observation).orElse("暂无可统计的在售商品");
    }

    /** 已召回样本里出现次数最多的类目 — 模型没传类目时用它兜底，空集返回 null。 */
    private @Nullable String dominantCategory() {
        Map<String, Long> counts = productHits.stream()
                .map(ProductHit::categoryName)
                .filter(Objects::nonNull)
                .filter(name -> !name.isBlank())
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        return counts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null);
    }

    /** 取平台可用分类清单原样回给模型；平台没配分类时给空集提示。 */
    @Tool(
            name = TOOL_LIST_CATEGORIES,
            description = "取平台可用分类清单；产出上架信息时 categoryName 必须原样取自这份清单",
            resultConverter = RetrievalObservations.ObservationTextConverter.class)
    public String listCategories(@ToolParam(description = "本步理由，不超过 20 字的中文概括") String thought) {
        List<String> categories = categoryCatalogPort.listAvailableCategoryNames();
        if (categories.isEmpty()) {
            return "平台暂无可用分类";
        }
        return "可用分类：" + String.join("、", categories);
    }

    /** 收敛信号 —— 模型调它即表示信息已够；本方法无副作用，参数只进 schema。 */
    @Tool(name = TOOL_FINISH, description = "合规结论与行情基准已足够产出上架信息，不再调用任何工具")
    public String finish(@ToolParam(description = "收敛理由，不超过 20 字的中文概括") String thought) {
        // 方法体永不执行，只为让 finish 出现在发给供应商的工具 schema 里
        return TOOL_FINISH;
    }
}
