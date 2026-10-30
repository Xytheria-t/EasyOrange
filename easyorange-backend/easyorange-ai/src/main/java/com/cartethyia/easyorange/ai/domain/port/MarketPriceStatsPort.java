package com.cartethyia.easyorange.ai.domain.port;

import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import java.util.Optional;

/**
 * 按类目统计在售行情 — 总体口径，不是检索 top-K 样本；实现放在组合根，ai 模块不碰商品表。
 */
public interface MarketPriceStatsPort {

    /** 类目不存在 / 无在售商品时返回 empty，调用方退回样本统计或「无行情」。 */
    Optional<PriceStats> stats(String categoryName);
}
