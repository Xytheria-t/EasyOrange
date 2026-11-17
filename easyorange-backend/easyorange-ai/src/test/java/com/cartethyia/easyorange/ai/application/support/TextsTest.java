package com.cartethyia.easyorange.ai.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 截断的边界只有两类：可空字段原样返回，代理对不能被切开（切开就是 utf8mb4 写失败的孤立代理）。 */
@DisplayName("Texts 文本截断 -> 测试")
class TextsTest {

    @Test
    @DisplayName("null 与未超长 -> 原样返回，不做拷贝或补省略号")
    void truncate_keepsShortValue() {
        assertThat(Texts.truncate(null, 8)).isNull();
        assertThat(Texts.truncate("退款规则", 8)).isEqualTo("退款规则");
    }

    @Test
    @DisplayName("超长 -> 截到上限")
    void truncate_cutsToLimit() {
        assertThat(Texts.truncate("abcdefghij", 4)).isEqualTo("abcd");
    }

    @Test
    @DisplayName("emoji -> 按码点截断，不留下半个代理对")
    void truncate_neverSplitsSurrogatePair() {
        String truncated = Texts.truncate("😀😀😀", 2);

        assertThat(truncated).isEqualTo("😀😀");
        assertThat(truncated.codePointCount(0, truncated.length())).isEqualTo(2);
    }
}
