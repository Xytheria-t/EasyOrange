package com.cartethyia.easyorange.config;

import java.util.Map;

/** 契约测试共用的 Map 深取值工具 — 按 key 链逐层下钻，任一层非 Map 或缺键返回 null。 */
final class TestYamls {

    private TestYamls() {}

    static Object dig(Object root, String... keys) {
        Object current = root;
        for (String key : keys) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(key);
        }
        return current;
    }
}
