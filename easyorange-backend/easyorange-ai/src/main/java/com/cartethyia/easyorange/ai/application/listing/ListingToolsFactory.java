package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.retrieval.KnowledgeRetrievalAppService;
import com.cartethyia.easyorange.ai.application.retrieval.ProductRetrievalAppService;
import com.cartethyia.easyorange.ai.domain.port.CategoryCatalogPort;
import com.cartethyia.easyorange.ai.domain.port.MarketPriceStatsPort;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 发布链路工具面装配 — 一次循环用的 {@link ListingTools} 从这里实例化，编排器不持有工具面背后的协作方
 * （与买家侧 {@code ChatToolsFactory} 同一取舍：为一次 {@code new} 承担依赖清单，换工具面独立演进）。
 * <p>
 * 只组装不加工；每次循环一份新实例是 {@link ListingTools} 自己的并发要求（召回累加器实例独占）。
 */
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
public class ListingToolsFactory {

    private final KnowledgeRetrievalAppService retrievalService;
    private final ProductRetrievalAppService productRetrievalService;
    private final CategoryCatalogPort categoryCatalogPort;
    private final MarketPriceStatsPort priceStatsPort;

    ListingTools create() {
        return new ListingTools(retrievalService, productRetrievalService, categoryCatalogPort, priceStatsPort);
    }
}
