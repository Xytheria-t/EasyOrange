package com.cartethyia.easyorange.adapter.outbound.product;

import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import com.cartethyia.easyorange.ai.domain.port.MarketPriceStatsPort;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 在售行情聚合 — 实现 ai 侧的 {@link MarketPriceStatsPort}，按类目名 join 商品表做 COUNT/MIN/MAX/AVG。
 * <p>
 * 放在组合根：ai 模块只认类目名（模型给的也是名称），名称到 ID 的解析与跨表读取属于应用模块职责。
 * 口径是全量在售商品，不是检索 top-K 样本 —— 样本均价会被召回质量左右，不能作为卖家定价基准。
 */
@Component
@RequiredArgsConstructor
public class JdbcMarketPriceStatsAdapter implements MarketPriceStatsPort {

    private static final String SQL = """
            SELECT COUNT(*) AS cnt,
                   MIN(p.price) AS min_price,
                   MAX(p.price) AS max_price,
                   AVG(p.price) AS avg_price
            FROM eo_product p
            JOIN eo_category c ON c.id = p.category_id
            WHERE p.status = 'ONLINE'
              AND p.del_flag = 0
              AND p.price > 0
              AND c.status = '1'
              AND c.del_flag = 0
              AND c.name = ?
            """;

    private final JdbcTemplate jdbcTemplate;

    @Override
    public Optional<PriceStats> stats(String categoryName) {
        if (categoryName == null || categoryName.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate.query(
                SQL,
                rs -> rs.next()
                        ? PriceStats.fromAggregate(
                                rs.getInt("cnt"),
                                rs.getBigDecimal("min_price"),
                                rs.getBigDecimal("max_price"),
                                rs.getBigDecimal("avg_price"))
                        : Optional.empty(),
                categoryName.trim());
    }
}
