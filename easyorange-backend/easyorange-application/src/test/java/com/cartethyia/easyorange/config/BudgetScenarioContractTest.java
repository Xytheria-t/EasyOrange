package com.cartethyia.easyorange.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * Token 预算场景契约 — 守住「yaml 键名写错不报错、整段预算静默失效」这条线。
 *
 * <p>绑定失败的症状不是异常：{@code AiProperties.Budget.scenarios} 绑成空 map，全部场景回退调用方的
 * 兜底常量，配置里的 chat 单用户日限随之消失（回退值 0 = 不限额），且单次调用不再下发供应商侧
 * {@code max_tokens}。单测手工绑 {@code budget.scenarios} 时永远绿，漏掉的正是真实 yaml —— 所以这里
 * 用真 Binder 绑仓库里的 application.yaml，而不是读 snakeyaml 的 Map（后者键名错了照样看得见）。
 */
@DisplayName("Token 预算场景契约")
class BudgetScenarioContractTest {

    private static final String SCENARIO_PREFIX = "easyorange.ai.budget.scenarios.";

    @Test
    @DisplayName("application.yaml 的 budget.scenarios 真绑到 AiProperties（键名写错会整段静默回退）")
    void yamlBindsEveryScenario() throws Exception {
        AiProperties properties = bindRealYaml();

        assertThat(properties.budget().scenarios())
                .as("easyorange.ai.budget.scenarios 一个场景都没绑上 —— 检查 yaml 键名是否与 AiProperties.Budget.scenarios 同名")
                .isNotEmpty();
        for (ModelCallScope scope : ModelCallScope.values()) {
            var budget = properties.budget().resolve(scope.budgetScenario());
            assertThat(budget)
                    .as("%s%s 未配置 —— 该场景预算与单次 max_tokens 都会退回代码兜底值", SCENARIO_PREFIX, scope.budgetScenario())
                    .isNotNull();
            assertThat(budget.maxTokensPerCall())
                    .as("%s%s.max-tokens-per-call 必须为正，否则不下发供应商侧 max_tokens", SCENARIO_PREFIX, scope.budgetScenario())
                    .isPositive();
        }
    }

    @Test
    @DisplayName("chat 单用户日限已绑上（回退值 0 是不限额，等于配额静默消失）")
    void chatPerUserLimitBinds() throws Exception {
        var chat = bindRealYaml().budget().resolve(ModelCallScope.CHAT.budgetScenario());

        assertThat(chat).as("%schat 未配置", SCENARIO_PREFIX).isNotNull();
        assertThat(chat.dailyTokenLimitPerUser())
                .as("%schat.daily-token-limit-per-user 未绑上 —— 单用户会吃穿整场景预算", SCENARIO_PREFIX)
                .isPositive();
    }

    /** 用仓库里的 application.yaml 建 Environment 再走真 Binder：占位符按缺省值解析，profile 文档按加载顺序叠加。 */
    private static AiProperties bindRealYaml() throws Exception {
        var environment = new StandardEnvironment();
        new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yaml"))
                .forEach(source -> environment.getPropertySources().addLast(source));
        return Binder.get(environment)
                .bind("easyorange.ai", Bindable.of(AiProperties.class))
                .orElseThrow(() -> new AssertionError("easyorange.ai 整段未绑上 —— application.yaml 解析或属性前缀失配"));
    }
}
