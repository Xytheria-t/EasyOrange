package com.cartethyia.easyorange.ai.application.support;

import org.jspecify.annotations.Nullable;

/**
 * 落库 / 回显前的文本截断 — 按码点而非 char 计数：直接 {@code substring} 会把 emoji 的代理对切成孤立代理，
 * utf8mb4 列写这种值会直接失败；而 trace / 调用日志的写入异常被吞掉，症状只是「日志莫名少一行」，很难查。
 */
public final class Texts {

    private Texts() {}

    /**
     * 截到 {@code maxChars} 个码点；不超长原样返回，null 原样返回（可空字段不必各自判空）。
     */
    public static @Nullable String truncate(@Nullable String value, int maxChars) {
        if (value == null || value.codePointCount(0, value.length()) <= maxChars) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, maxChars));
    }
}
