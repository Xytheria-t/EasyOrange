package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.application.llm.TokenBudgetGuard;
import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import com.cartethyia.easyorange.ai.domain.port.TokenBudgetStorePort.TokenReservation;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * 对话场景的日预算前置判定 ——「流式入口预留」与「循环中途降级」两个生效点；解析与判定在
 * {@link TokenBudgetGuard}（配置优先、此处兜底常量），本类只锁 chat 的场景键与兜底值。
 * <p>
 * 在链路里的位置：{@code ChatAppService} 的非流式 / 流式两个入口调 {@link #tryReserve(String)}，{@code ChatToolLoop}
 * 把它作为 {@code Spec#budgetExhausted} 注入内核、每轮问一次。
 * <p>
 * 流式路径手动预留而不挂 {@code @TokenBudget}：切面在<b>代理边界</b>抛预算异常、早于方法体，{@code streamAnswer}
 * 转 error 事件的路由接不到，预算提示会落成 Controller 的通用降级文案。不放进工具调用循环：预算是「这次调用还能
 * 不能发出去」的治理决策，属 chat 特性而非循环执行器；兜底值须与 {@code application.yaml} 的 chat 场景一致。
 * <p>{@code budget.enabled=false} 与切面同语义（整条治理关闭）；只关切面那条路会让同一开关在两条链路上给出相反结果。
 */
@Component
@RequiredArgsConstructor
public class ChatTokenBudget {

    /** 预算场景键取自 {@link ModelCallScope}（枚举名小写），与 yaml / 记账的场景键单点同源不重写。 */
    private static final String CHAT_SCENARIO = ModelCallScope.CHAT.budgetScenario();

    /** yaml 场景缺失时的兜底 —— 须与 {@code application.yaml} 的 chat 场景值一致。 */
    static final int DEFAULT_MAX_TOKENS_PER_CALL = 1500;

    static final int DEFAULT_DAILY_LIMIT = 300_000;

    private final TokenBudgetGuard tokenBudgetGuard;
    private final AiProperties aiProperties;

    /** 流式入口的原子预留 — 预留失败（返回 null）即日预算耗尽，调用方转 error 事件；成功必须配对释放（请求结束 finally），
     * 与切面同一条 tryReserve 协议，只是流式路径没有切面边界。 */
    public @Nullable TokenReservation tryReserve() {
        return tryReserve(null);
    }

    /** 带用户归属的预留 — 全局日限与用户日限同时判，任一不足即拒绝（用户限未配置时等价于全局） 。 */
    public @Nullable TokenReservation tryReserve(@Nullable String userId) {
        if (!aiProperties.budget().enabled()) {
            // 治理关闭时放行且不占额度：空句柄的 release 无副作用，调用方的 finally 照常成立
            return TokenReservation.NOOP;
        }
        var budget = tokenBudgetGuard.resolve(CHAT_SCENARIO, DEFAULT_MAX_TOKENS_PER_CALL, DEFAULT_DAILY_LIMIT);
        return tokenBudgetGuard.tryReserve(CHAT_SCENARIO, budgetSubject(userId), budget);
    }

    /** 日预算余量不足即 true；{@code dailyTokenLimit <= 0} 表示不限。用量含在途预留（并发口径）。 */
    public boolean exhausted() {
        return exhausted(null);
    }

    /** 带用户归属的只读检查 — 循环每轮问一次，防止单用户请求在会话锁内绕过用户配额。 */
    public boolean exhausted(@Nullable String userId) {
        if (!aiProperties.budget().enabled()) {
            return false;
        }
        return tokenBudgetGuard.exhausted(
                CHAT_SCENARIO, budgetSubject(userId), DEFAULT_MAX_TOKENS_PER_CALL, DEFAULT_DAILY_LIMIT);
    }

    /** 评估跑批不占真实用户配额 —— machine 主体只受全局日限约束。 */
    private static @Nullable String budgetSubject(@Nullable String userId) {
        return ChatToolLoop.MACHINE_SUBJECT.equals(userId) ? null : userId;
    }
}
