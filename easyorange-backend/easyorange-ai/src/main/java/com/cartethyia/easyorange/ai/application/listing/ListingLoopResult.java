package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopOutcome;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * 发布链路循环结果 — 召回物与行情统计供最终生成拼观察块；outcome / rounds / toolPath 口径见
 * {@code ToolLoopKernel.Result}。与买家侧 {@code ChatToolLoop.Result} 同构，但发布链路没有
 * product_detail / 偏好，故无详情列表。
 */
public record ListingLoopResult(
        List<KnowledgeHit> knowledgeHits,
        List<ProductHit> productHits,
        @Nullable PriceStats marketStats,
        ToolLoopOutcome outcome,
        int rounds,
        List<String> toolPath) {}
