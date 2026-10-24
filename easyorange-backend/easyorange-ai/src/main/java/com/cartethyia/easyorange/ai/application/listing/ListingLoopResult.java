package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.toolcall.ToolLoopOutcome;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import java.util.List;

/**
 * 发布链路循环结果 — 召回物供最终生成拼观察块（行情由生成侧按累加器现算，不入记录）；outcome / rounds /
 * toolPath 口径见 {@code ToolLoopKernel.Result}。与买家侧 {@code ChatToolLoop.Result} 同构，但发布链路
 * 没有 product_detail / 偏好，故无详情列表。
 */
public record ListingLoopResult(
        List<KnowledgeHit> knowledgeHits,
        List<ProductHit> productHits,
        ToolLoopOutcome outcome,
        int rounds,
        List<String> toolPath) {}
