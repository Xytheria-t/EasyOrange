package com.cartethyia.easyorange.adapter.outbound.product;

import com.cartethyia.easyorange.ai.domain.model.CategorySummary;
import com.cartethyia.easyorange.ai.domain.port.CategoryPort;
import com.cartethyia.easyorange.product.application.query.CategoryQueryHandler;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * 公开类目适配器 — 实现 ai 模块的 {@link CategoryPort}（MCP 工具面浏览 + 拍照识别清单共用）。
 * <p>
 * 两个口径共用 {@link CategoryQueryHandler} 一条路径（带缓存、经 read model）：同一张表若有两个事实来源，
 * 过滤规则（level / status）就会各写一遍、迟早漂 —— 类目怎么过滤只有 product 模块说了算。
 */
@Component
@RequiredArgsConstructor
public class CategoryAdapter implements CategoryPort {

    private final CategoryQueryHandler categoryQueryHandler;

    @Override
    public List<CategorySummary> list(@Nullable String parentId) {
        return categoryQueryHandler.getCategories(parentId).stream()
                .map(cat -> new CategorySummary(
                        cat.id(), cat.name(), cat.level() == null ? 0 : cat.level(), cat.productCount()))
                .toList();
    }

    /** 一级清单由 {@link #list}(null) 投影 —— 禁用类目已在 product 侧按 status 过滤，这里不重复判。 */
    @Override
    public List<String> listAvailableCategoryNames() {
        return list(null).stream().map(CategorySummary::name).toList();
    }
}
