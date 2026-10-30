package com.cartethyia.easyorange.ai.application.dto;

import java.math.BigDecimal;

/**
 * 拍照识别的产出 — 与上架表单直接对接的字段，每个都流向上架表单或落库；无消费方的字段不进输出。
 * <p>
 * 类目给名称不给 ID：模型猜的 ID 不可信，真实 ID 由前端按名称反查。
 * <p>
 * 合规结论单独成字段而不是只写进 description：前端据此阻断禁售发布、管理端据此统计拦截量；
 * 状态取 ALLOWED / RESTRICTED / PROHIBITED / UNKNOWN（UNKNOWN = 没查到明确依据，不等于允许）。
 * <p>
 * {@code imageUsed} 由服务端回填（模型不产出该字段）：视觉识别不可用时链路退化为纯文本，前端据此提示
 * 卖家核对标题与描述。
 */
public record AutoListingResult(
        String title,
        String description,
        BigDecimal price,
        String categoryName,
        String conditionLevel,
        String location,
        String complianceStatus,
        String complianceReason,
        boolean imageUsed) {}
