package com.cartethyia.easyorange.product.domain.valueobject;

import com.cartethyia.easyorange.common.util.BizRequire;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Objects;

/** 分类名称 — 首尾空白在值对象边界裁掉（否则「手机」与「手机 」会被当成两个不同的同级名称）。 */
public record CategoryName(@JsonValue String value) {

    private static final int MAX_LENGTH = 20;

    public CategoryName {
        if (value != null) {
            value = value.strip();
        }
        BizRequire.notBlank(value, "分类名称不能为空");
        // notBlank 的 @Contract 仅 JetBrains 系分析器认识；requireNonNull 把非空结论声明给 ECJ 等空值分析
        value = Objects.requireNonNull(value);
        BizRequire.requireTrue(value.length() <= MAX_LENGTH, "分类名称最长" + MAX_LENGTH + "个字符");
    }

    @JsonCreator
    public static CategoryName of(String value) {
        return new CategoryName(value);
    }
}
