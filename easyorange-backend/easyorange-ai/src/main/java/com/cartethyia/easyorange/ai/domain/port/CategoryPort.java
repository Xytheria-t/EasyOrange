package com.cartethyia.easyorange.ai.domain.port;

import com.cartethyia.easyorange.ai.domain.model.CategorySummary;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * 类目读取端口 — 两个口径共用一条事实来源（类目怎么过滤只有 product 模块说了算）：MCP 类目浏览 /
 * 树查询走 {@link #list}，拍照识别的类目约束走 {@link #listAvailableCategoryNames}。
 * <p>
 * 端口由 ai 定义、实现在 easyorange-application（经 product 的类目查询，带缓存），方向同
 * {@link ProductDetailPort}：只读消费、不碰其领域模型。清单必须进 prompt：不写时模型会编「看起来对」的
 * 类目名，与平台对不上整条被丢、类别填充率折半。
 */
public interface CategoryPort {

    /** {@code parentId} 为空返回一级类目，否则返回其直接子类目；计数为类目下在售商品数。 */
    List<CategorySummary> list(@Nullable String parentId);

    /**
     * 拍照识别的可用类目名 — 只给一级类目：必须与发布页下拉同一口径，喂二级叶子名时前端
     * {@code categories.find(name)} 匹配不到 ID，类别回填必空。
     */
    List<String> listAvailableCategoryNames();
}
