package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.dto.AutoListingResult;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import com.cartethyia.easyorange.product.domain.enums.ConditionLevel;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

/**
 * 模型输出的边界净化 — 结构化输出只保证「是合法 JSON」，不保证「合业务约束」；越界字段置空或截断，不整单
 * 拒绝：标题描述大概率仍可用，脏值一旦随 {@code ai_suggestion} 快照落库就会污染采纳率（唯一不靠 LLM 评
 * LLM 的质量数字）。
 * <p>
 * 长度上限对齐下游发布契约（{@code ProductCreateRequest} / {@code AiSuggestionSnapshot}）：超长值会让创建
 * 请求 400，而快照存的是建议原值、卖家在表单里改不动 —— 只能在 AI 出口截断。截断而非置空是因为长度越界
 * 不改变语义（价格、类目越界则不同）。
 */
@Slf4j
final class ListingResultSanitizer {

    /** 模型输出的合规状态白名单；越界统一收敛成 UNKNOWN（未知不等于允许）。 */
    private static final Set<String> COMPLIANCE_STATUSES = Set.of("ALLOWED", "RESTRICTED", "PROHIBITED", "UNKNOWN");

    private static final int COMPLIANCE_REASON_MAX_CHARS = 200;

    private static final int TITLE_MAX_CHARS = 200;

    private static final int DESCRIPTION_MAX_CHARS = 2000;

    private static final int LOCATION_MAX_CHARS = 100;

    private ListingResultSanitizer() {}

    static AutoListingResult sanitize(
            AutoListingResult listing, @Nullable PriceStats priceStats, List<String> categories, boolean imageUsed) {
        String complianceStatus = normalizeComplianceStatus(listing.complianceStatus());
        var sanitized = new AutoListingResult(
                truncate(listing.title(), TITLE_MAX_CHARS),
                truncate(listing.description(), DESCRIPTION_MAX_CHARS),
                sanitizePrice(listing.price(), priceStats),
                // 模型可能漏字段：contains(null) 在不可变集合上直接 NPE，先判空
                listing.categoryName() != null && categories.contains(listing.categoryName())
                        ? listing.categoryName()
                        : null,
                isValidConditionLevel(listing.conditionLevel()) ? listing.conditionLevel() : null,
                truncate(listing.location(), LOCATION_MAX_CHARS),
                complianceStatus,
                normalizeComplianceReason(listing.complianceReason(), complianceStatus),
                imageUsed);
        // imageUsed 是服务端回填字段，比较脏值时对齐成同一取值，否则每次成功生成都会误报
        var original = new AutoListingResult(
                listing.title(),
                listing.description(),
                listing.price(),
                listing.categoryName(),
                listing.conditionLevel(),
                listing.location(),
                listing.complianceStatus(),
                listing.complianceReason(),
                imageUsed);
        if (!sanitized.equals(original)) {
            log.warn(
                    "action=auto_listing_sanitized, titleChars={}, descriptionChars={}, price={}, categoryName={}, conditionLevel={}, compliance={}",
                    lengthOf(listing.title()),
                    lengthOf(listing.description()),
                    listing.price(),
                    listing.categoryName(),
                    listing.conditionLevel(),
                    listing.complianceStatus());
        }
        return sanitized;
    }

    private static @Nullable BigDecimal sanitizePrice(@Nullable BigDecimal price, @Nullable PriceStats priceStats) {
        if (price == null || price.signum() <= 0) {
            return null;
        }
        return priceStats != null && !priceStats.isReasonable(price) ? null : price;
    }

    /** 截断按码点而非 char：直接 substring 会把 emoji 的代理对切成非法字符。 */
    private static @Nullable String truncate(@Nullable String value, int maxChars) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.codePointCount(0, trimmed.length()) > maxChars
                ? trimmed.substring(0, trimmed.offsetByCodePoints(0, maxChars))
                : trimmed;
    }

    private static int lengthOf(@Nullable String value) {
        return value == null ? 0 : value.codePointCount(0, value.length());
    }

    /** 模型可能把状态写成小写或自造词；白名单外统一 UNKNOWN，不让脏值流进前端判定。 */
    private static String normalizeComplianceStatus(@Nullable String status) {
        if (status == null || status.isBlank()) {
            return "UNKNOWN";
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        return COMPLIANCE_STATUSES.contains(normalized) ? normalized : "UNKNOWN";
    }

    private static String normalizeComplianceReason(@Nullable String reason, String status) {
        if (reason == null || reason.isBlank()) {
            return "UNKNOWN".equals(status) ? "未获得明确的合规结论" : "";
        }
        String trimmed = reason.trim();
        return trimmed.length() > COMPLIANCE_REASON_MAX_CHARS
                ? trimmed.substring(0, COMPLIANCE_REASON_MAX_CHARS)
                : trimmed;
    }

    /** 成色码白名单复用 product 侧 {@link ConditionLevel}（code 1~4 的单一来源）；fromCode 对未知码 fail-fast，这里按「不合法」收敛。 */
    private static boolean isValidConditionLevel(@Nullable String value) {
        if (value == null) {
            return false;
        }
        try {
            ConditionLevel.fromCode(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
