package com.cartethyia.easyorange.ai.application.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jspecify.annotations.Nullable;

/**
 * AI 对话请求 — 多轮会话靠 sessionId 关联（短期记忆在 Redis，TTL 24h）。
 *
 * @param question    用户问题；2000 字上限是单次成本护栏 —— 限流管频次、预算管总量、长度管单次。question
 *                    原样进 stale 缓存键、embedding 调用与生成 prompt（token 裁剪只裁历史、不裁当前问题）；
 *                    2000 字按 TokenEstimator 的 CJK 0.7 口径 ≈ 1400 token，贴 chat 场景 maxTokensPerCall=1500
 * @param sessionId   会话 ID（前端生成，首轮可空）
 * @param regenerate  重新生成：跳过语义缓存查找，新回答照常回填（聊天页「重新回答」）；语义缓存命中会让
 *                    同一个问题永远拿回同一条回答，用户要换一版就得显式跳过查找
 */
public record ChatRequest(
        @NotBlank(message = "问题不能为空") @Size(max = 2000, message = "问题长度不能超过 2000 字")
        String question,

        @Nullable String sessionId,
        boolean regenerate) {}
