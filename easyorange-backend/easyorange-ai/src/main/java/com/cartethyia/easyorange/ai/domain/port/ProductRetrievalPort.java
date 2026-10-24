package com.cartethyia.easyorange.ai.domain.port;

import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import java.util.List;

/**
 * 在售商品检索端口 — 对话式找货的召回侧（product 即 product 模块 {@code eo_product} 的在售商品，
 * {@code productId = product.id}），与 {@code KnowledgeIndexPort} 同形态、语料换成「在售商品」。
 * 两路独立召回 + 排名融合，不合成一次「knn + query 同请求」（同请求拿不到各自排名，见实现类注释）；
 * 只读消费方，商品索引由 product 模块维护。
 */
public interface ProductRetrievalPort {

    /**
     * 两路召回并融合，返回排序后的商品命中。
     *
     * @param query 关键词（空则只跑向量那一路）
     * @param queryEmbedding 查询向量（空则只跑 BM25 那一路）
     */
    List<ProductHit> search(String query, List<Float> queryEmbedding, int topK);

    boolean isAvailable();
}
