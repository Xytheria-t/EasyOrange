package com.cartethyia.easyorange.ai.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cartethyia.easyorange.ai.testsupport.PropertyBindings;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 配置约束的绑定期契约 —— {@code @Validated} 与嵌套 {@code @Valid} 级联只在起服时生效，挂漏一处
 * {@code @Valid} 的表现是约束静默失效（非法值照样绑定成功，运行时才出怪值）。本测试用同一套
 * jakarta Validator 把「哪个槽位受校验、0 是不是非法值」钉在不起服也能跑的形式上。
 */
@DisplayName("AiProperties 约束契约")
class AiPropertiesValidationTest {

    private static final Validator VALIDATOR =
            Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    @DisplayName("嵌套槽位的约束经 @Valid 级联 —— 非法值在绑定期被拦")
    void nestedConstraintsAreEnforced() {
        assertViolates("tool-loop.max-rounds", "0", "toolLoop.maxRounds");
        assertViolates("tool-loop.max-rounds", "11", "toolLoop.maxRounds");
        assertViolates("semantic-cache.similarity-threshold", "1.5", "semanticCache.similarityThreshold");
        assertViolates("embedding.dimensions", "0", "embedding.dimensions");
    }

    @Test
    @DisplayName("预算字段的 0 是「关」不是「耗尽」——不触发校验")
    void zeroBudgetMeansOffNotExhausted() {
        var props = PropertyBindings.bind(
                AiProperties.class,
                "budget.scenarios.chat.max-tokens-per-call",
                "0",
                "budget.scenarios.chat.daily-token-limit",
                "0");
        assertThat(VALIDATOR.validate(props)).isEmpty();
    }

    @Test
    @DisplayName("两条默认值路径（裸绑 / 构造器兜底）产出的都是合法实例")
    void bothFallbackPathsProduceValidInstances() {
        assertThat(VALIDATOR.validate(PropertyBindings.bind(AiProperties.class)))
                .isEmpty();
        assertThat(VALIDATOR.validate(new AiProperties(
                        null, null, null, null, null, null, null, null, null, null, null, null, null, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("锁等待不得超过流预算的一半 —— 构造器兜底路径违反即抛")
    void streamTimeoutMustCoverSessionLockWait() {
        var chat = new AiProperties.Chat(24, 6, 2000, 200);
        var stream = new AiProperties.Stream(120000);
        assertThatThrownBy(() -> new AiProperties(
                        null, null, null, null, null, null, null, null, null, null, chat, stream, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stream.timeout-ms");
    }

    @Test
    @DisplayName("锁等待不得超过流预算的一半 —— 绑定路径同样拦截")
    void streamTimeoutMustCoverSessionLockWaitViaBinding() {
        assertThatThrownBy(() -> PropertyBindings.bind(AiProperties.class, "chat.session-lock-wait-seconds", "200"))
                .hasStackTraceContaining("stream.timeout-ms");
    }

    @Test
    @DisplayName("流预算必须大于生成槽位单次超时 —— 否则循环降级后没有时间出答案")
    void streamTimeoutMustCoverGenerationCall() {
        var text = new AiProperties.Text(null, null, null, null, 120000);
        assertThatThrownBy(() -> new AiProperties(
                        text, null, null, null, null, null, null, null, null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("text.timeout");
    }

    private static void assertViolates(String key, String value, String path) {
        assertThat(VALIDATOR.validate(PropertyBindings.bind(AiProperties.class, key, value)))
                .as("%s=%s 未产生校验违规 —— @Valid 是否挂漏？", key, value)
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly(path);
    }
}
