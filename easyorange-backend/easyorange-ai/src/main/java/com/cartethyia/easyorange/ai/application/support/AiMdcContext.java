package com.cartethyia.easyorange.ai.application.support;

import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;

/**
 * AI 调用归属的 MDC 上下文 — userId / sessionId 进 MDC，由调用日志、工具 trace、Langfuse span 属性统一读取。
 * <p>
 * 为什么走 MDC 而不是参数：归属是横切关注点，{@code ModelCaller} 有十余个调用点，逐个加参数会让业务签名被
 * 观测需求污染；MDC 已由 Micrometer Tracing 承载 {@code traceId}，流式线程又经 {@code MdcTaskDecorator}
 * 复制，同一套机制复用即可。{@code MACHINE_SUBJECT}（评估跑批）不收成真实用户，避免评估消耗记到某个用户头上。
 * <p>
 * 开闭成对：{@link #open} 返回的句柄恢复进入前的值，嵌套调用（发布链路 generate → loop）不会把外层上下文
 * 清掉；线程复用下也不会残留上一个请求的归属。
 */
public final class AiMdcContext {

    /** 与 traceId 并列的 MDC 键；命名带 ai 前缀，避免与全局日志字段同名。 */
    public static final String USER_KEY = "aiUserId";

    public static final String SESSION_KEY = "aiSessionId";

    private AiMdcContext() {}

    /** 打开一次调用的归属；machine 主体收成 null（评估不算某个真实用户的账）。 */
    public static Scope open(@Nullable String userId, @Nullable String sessionId) {
        var user = isMachine(userId) ? null : blankToNull(userId);
        var session = blankToNull(sessionId);
        String previousUser = MDC.get(USER_KEY);
        String previousSession = MDC.get(SESSION_KEY);
        putOrRemove(USER_KEY, user);
        putOrRemove(SESSION_KEY, session);
        return () -> {
            putOrRemove(USER_KEY, previousUser);
            putOrRemove(SESSION_KEY, previousSession);
        };
    }

    public static @Nullable String userId() {
        return MDC.get(USER_KEY);
    }

    public static @Nullable String sessionId() {
        return MDC.get(SESSION_KEY);
    }

    public static @Nullable String traceId() {
        return MDC.get("traceId");
    }

    private static boolean isMachine(@Nullable String userId) {
        return "machine".equals(userId);
    }

    /** 恢复进入前的值 —— MDC.putCloseable 只 remove 不还原，嵌套调用必须自己存快照。 */
    private static void putOrRemove(String key, @Nullable String value) {
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }

    private static @Nullable String blankToNull(@Nullable String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 可嵌套的关闭句柄；close 幂等由 MDC 的 Closeable 实现保证。 */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
