package com.cartethyia.easyorange.product.domain.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.cartethyia.easyorange.common.enums.BaseCodeEnum;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 分类启用状态 — 0 禁用 / 1 启用（对应 {@code eo_category.status} 的 TINYINT）。
 * <p>
 * status 用枚举而非裸 {@code Integer}：「禁用即不出现」是类型系统保证的，
 * 不靠每条读路径各判各的（裸值时代三条路径只有一处过滤对了）。
 */
@Getter
@AllArgsConstructor
public enum CategoryStatus implements BaseCodeEnum {
    DISABLED("0", "禁用"),
    ENABLED("1", "启用");

    @EnumValue
    @JsonValue
    private final String code;

    private final String desc;

    public static CategoryStatus fromCode(String code) {
        return BaseCodeEnum.fromCode(CategoryStatus.class, code);
    }

    /** 是否启用。 */
    public boolean isEnabled() {
        return this == ENABLED;
    }
}
