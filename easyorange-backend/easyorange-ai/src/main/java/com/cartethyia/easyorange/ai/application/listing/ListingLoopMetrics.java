package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.dto.AutoListingResult;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopListener;
import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopMetricsSupport;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * 发布链路指标 — {@code easyorange.ai.listing.*} 命名空间，与买家侧同构、不同命名空间（埋点形状见
 * {@link ToolLoopMetricsSupport}）。两条链路的轮数分布 / 降级率分开看：发布链路每轮都是定价与合规的必经查证，
 * 降级语义更重。{@code finish} 无执行体，不入工具名单（其分布由 {@code loop{outcome=finished}} 计）。
 * <p>
 * 另记产出缺口：price 缺失按归因分开计数、合规按四态分布，除以 {@code generation} 即「平台数据不够」的
 * 覆盖率口径 —— 没有这两条曲线，数据缺口只能靠翻日志猜。
 */
@Component
public class ListingLoopMetrics extends ToolLoopMetricsSupport implements ToolLoopListener {

    private static final String METRIC_PREFIX = "easyorange.ai.listing";

    private static final List<String> TRACKED_TOOLS = List.of(
            ListingTools.TOOL_KNOWLEDGE_SEARCH,
            ListingTools.TOOL_PRODUCT_SEARCH,
            ListingTools.TOOL_MARKET_PRICE_STATS,
            ListingTools.TOOL_LIST_CATEGORIES);

    /** price 缺失的三种归因：无行情证据 / 有证据但模型留空 / 模型给了价但越界被净化拦下。 */
    private static final List<String> PRICE_MISSING_REASONS = List.of("no_evidence", "model_null", "rejected");

    private static final List<String> COMPLIANCE_STATUSES = List.of("allowed", "restricted", "prohibited", "unknown");

    private final Counter generationCounter;
    private final Map<String, Counter> priceMissingCounters;
    private final Map<String, Counter> complianceCounters;

    public ListingLoopMetrics(MeterRegistry meterRegistry) {
        super(meterRegistry, METRIC_PREFIX, TRACKED_TOOLS, "发布链路每次循环出口的决策轮数（含 finish 轮，故障哨兵不入分布）");
        this.generationCounter = meterRegistry.counter(METRIC_PREFIX + ".generation");
        this.priceMissingCounters = new LinkedHashMap<>();
        for (String reason : PRICE_MISSING_REASONS) {
            priceMissingCounters.put(reason, meterRegistry.counter(METRIC_PREFIX + ".price.missing", "reason", reason));
        }
        this.complianceCounters = new LinkedHashMap<>();
        for (String status : COMPLIANCE_STATUSES) {
            complianceCounters.put(status, meterRegistry.counter(METRIC_PREFIX + ".compliance", "status", status));
        }
    }

    /**
     * 记一次成功生成的产出缺口 — 分母只含成功生成（失败请求没有产出，混进分母会把缺口率稀释成假象）。
     * tag 值都是封闭集；合规状态经净化白名单，未命中一律落 {@code unknown}。
     */
    public void recordGeneration(
            @Nullable PriceStats stats, @Nullable BigDecimal modelPrice, AutoListingResult result) {
        generationCounter.increment();
        if (result.price() == null) {
            priceMissingCounters.get(priceMissingReason(stats, modelPrice)).increment();
        }
        String status = result.complianceStatus() == null
                ? "unknown"
                : result.complianceStatus().toLowerCase(Locale.ROOT);
        complianceCounters
                .getOrDefault(status, complianceCounters.get("unknown"))
                .increment();
    }

    private static String priceMissingReason(@Nullable PriceStats stats, @Nullable BigDecimal modelPrice) {
        if (stats == null) {
            return "no_evidence";
        }
        return modelPrice == null || modelPrice.signum() <= 0 ? "model_null" : "rejected";
    }
}
