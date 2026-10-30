package com.cartethyia.easyorange.ai.domain.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 在售商品的价格统计 — market_price_stats 工具的观察物（件数 / 均价 / 价格区间，零 LLM 调用）。
 * <p>
 * 优先按类目从商品表全量聚合（总体口径），取不到时才退回检索结果的 top-K 样本；
 * {@link #count()} 是<b>有效价格件数</b>而非入参件数：面议（price 为 null）与非正价不进统计，也不能算进均价分母。
 */
public final class PriceStats {

    /** 建议价合理带的上下界：留足成色/配件调整空间，同时拦住数量级幻觉。 */
    private static final BigDecimal LOWER_FACTOR = new BigDecimal("0.5");

    private static final BigDecimal UPPER_FACTOR = new BigDecimal("2");

    /**
     * 可信样本下限 —— 低于这件数时「均价」只是个别卖家的挂价，不足以为定价基准。观察文案要把这个事实
     * 明确写给模型，否则 n=1 的「均价」会被当成市场价直接采用。
     */
    // ponytail: 3 件是拍脑袋下限，类目样本充足后改按分位数与置信区间判定
    private static final int MIN_RELIABLE_SAMPLE = 3;

    private final int count;
    private final BigDecimal min;
    private final BigDecimal max;
    private final BigDecimal avg;

    private PriceStats(int count, BigDecimal min, BigDecimal max, BigDecimal avg) {
        this.count = count;
        this.min = min;
        this.max = max;
        this.avg = avg;
    }

    /** 无有效价格（空列表 / 全为 null / 全为非正）时返回 empty。 */
    public static Optional<PriceStats> of(List<ProductHit> hits) {
        if (hits == null) {
            return Optional.empty();
        }
        List<BigDecimal> prices = hits.stream()
                .filter(Objects::nonNull)
                .map(ProductHit::price)
                .filter(price -> price != null && price.signum() > 0)
                .toList();
        if (prices.isEmpty()) {
            return Optional.empty();
        }
        BigDecimal min = prices.stream().min(BigDecimal::compareTo).orElseThrow();
        BigDecimal max = prices.stream().max(BigDecimal::compareTo).orElseThrow();
        BigDecimal avg = prices.stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(prices.size()), 0, RoundingMode.HALF_UP);
        return Optional.of(new PriceStats(prices.size(), min, max, avg));
    }

    /** 商品表聚合结果 — SQL 的 COUNT/MIN/MAX/AVG 原样传入；无有效行时返回 empty。 */
    public static Optional<PriceStats> fromAggregate(int count, BigDecimal min, BigDecimal max, BigDecimal avg) {
        if (count <= 0 || min == null || max == null || avg == null) {
            return Optional.empty();
        }
        return Optional.of(new PriceStats(count, min, max, avg));
    }

    /**
     * 建议价是否落在行情合理带内 —— 生成器 prompt 要求「取均价或区间内合理值」，但 json_object 不保证
     * 模型照做，落表前用同一份统计再兜一道。
     */
    // ponytail: 0.5x-2x 固定倍数，类目样本足够后改按分位数判定
    public boolean isReasonable(BigDecimal price) {
        if (price == null || price.signum() <= 0) {
            return false;
        }
        BigDecimal lower = min.multiply(LOWER_FACTOR);
        BigDecimal upper = max.multiply(UPPER_FACTOR);
        return price.compareTo(lower) >= 0 && price.compareTo(upper) <= 0;
    }

    /** 与观察文本里的 N 同源（面议 / 非正价不计）。 */
    public int count() {
        return count;
    }

    /** 保留入参精度；比较用 compareTo，展示走 {@link #observation()}。 */
    public BigDecimal min() {
        return min;
    }

    public BigDecimal max() {
        return max;
    }

    /** HALF_UP 取整到整数——不要改精度：观察文案把均价当整数报给模型，拆成小数会诱导它自己再算一遍。 */
    public BigDecimal avg() {
        return avg;
    }

    /** 观察文案：样本量不达标时显式标「样本不足」，让生成侧按 prompt 规则降级而不是拿个别挂价当市场价。 */
    public String observation() {
        String range = min.compareTo(max) == 0
                ? "均为 %s".formatted(MoneyFormat.render(min))
                : "价格区间 %s-%s".formatted(MoneyFormat.render(min), MoneyFormat.render(max));
        String sample =
                count < MIN_RELIABLE_SAMPLE ? "当前仅 %d 件在售（样本不足，仅作参考）".formatted(count) : "当前 %d 件在售".formatted(count);
        return "%s，均价 %s，%s".formatted(sample, MoneyFormat.render(avg), range);
    }
}
