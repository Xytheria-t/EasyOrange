package com.cartethyia.easyorange.ai.application.listing;

import static org.assertj.core.api.Assertions.assertThat;

import com.cartethyia.easyorange.ai.application.dto.AutoListingResult;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ListingResultSanitizer 测试")
class ListingResultSanitizerTest {

    private static final List<String> CATEGORIES = List.of("手机数码", "图书教材");

    @Test
    @DisplayName("超长字段按发布契约截断（标题 200 / 描述 2000 / 地点 100），不整单拒绝")
    void truncatesOverlongFields() {
        AutoListingResult result = ListingResultSanitizer.sanitize(
                listing("标".repeat(250), "描".repeat(2100), "地".repeat(120)), null, CATEGORIES, true);

        assertThat(result.title()).hasSize(200);
        assertThat(result.description()).hasSize(2000);
        assertThat(result.location()).hasSize(100);
        assertThat(result.imageUsed()).isTrue();
    }

    @Test
    @DisplayName("截断按码点：emoji 不会被切成半个代理对")
    void truncationKeepsSurrogatePairsIntact() {
        String title = "a".repeat(199) + "😀".repeat(5);

        AutoListingResult result = ListingResultSanitizer.sanitize(listing(title, "", ""), null, CATEGORIES, true);

        assertThat(result.title().codePointCount(0, result.title().length())).isEqualTo(200);
        assertThat(result.title()).endsWith("😀");
    }

    @Test
    @DisplayName("清单外类目 / 非法成色 / 自造合规状态 / 越界价格统一收敛，imageUsed 原样透传")
    void invalidValuesConverge() {
        PriceStats stats = PriceStats.fromAggregate(
                        10, new BigDecimal("1000"), new BigDecimal("2000"), new BigDecimal("1500"))
                .orElseThrow();

        AutoListingResult result = ListingResultSanitizer.sanitize(
                new AutoListingResult("标题", "描述", new BigDecimal("999999"), "不存在的类目", "9", "上海", "maybe", "", false),
                stats,
                CATEGORIES,
                false);

        assertThat(result.price()).isNull();
        assertThat(result.categoryName()).isNull();
        assertThat(result.conditionLevel()).isNull();
        assertThat(result.complianceStatus()).isEqualTo("UNKNOWN");
        assertThat(result.complianceReason()).isEqualTo("未获得明确的合规结论");
        assertThat(result.imageUsed()).isFalse();
    }

    @Test
    @DisplayName("模型漏 categoryName -> 置空而不是 NPE（不可变集合 contains(null) 会炸）")
    void nullCategoryDoesNotThrow() {
        AutoListingResult result = ListingResultSanitizer.sanitize(
                new AutoListingResult("标题", "描述", null, null, "2", "", "ALLOWED", "", false), null, CATEGORIES, true);

        assertThat(result.categoryName()).isNull();
    }

    private static AutoListingResult listing(String title, String description, String location) {
        return new AutoListingResult(
                title, description, new BigDecimal("8500"), "手机数码", "2", location, "ALLOWED", "", false);
    }
}
