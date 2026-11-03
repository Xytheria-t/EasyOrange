package com.cartethyia.easyorange.ai.application.toolcall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

import com.cartethyia.easyorange.ai.domain.exception.ChatStreamAbortedException;
import com.cartethyia.easyorange.ai.domain.model.ChatSource;
import com.cartethyia.easyorange.ai.domain.model.ToolCallStepTrace;
import com.cartethyia.easyorange.ai.domain.model.ToolCallStepView;
import com.cartethyia.easyorange.ai.domain.model.ToolLoopOutcomeView;
import com.cartethyia.easyorange.ai.domain.port.ChatStreamHandler;
import com.cartethyia.easyorange.ai.domain.port.ToolCallStepTracePort;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * ToolLoopKernel 的契约测试 — 不经任何链路编排器，用脚本化决策桩与最小工具桩直接锁机制语义：
 * 四条出口、协议回填、步序跨轮连续、finish 收敛轮、失败观察与 error / 中断的记账分界。
 * <p>
 * 链路语义（首轮上下文、降级动作、记账场景）归 ChatToolLoopTest / AutoListingAppServiceTest；
 * 这里只钉「两条主线共用的那部分」，机制一变两条链路的测试同时受保护。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ToolLoopKernel (编排内核契约) -> 测试")
class ToolLoopKernelTest {

    @Mock
    private ToolCallStepTracePort tracePort;

    // ── 桩 ──

    /** 脚本化决策桩 — 逐轮弹出预置步骤，脚本耗尽返回空列表（决策失败）；记录每轮收到的消息供协议断言。 */
    private static final class ScriptedDecider implements RoundPlanner {

        private final ArrayDeque<List<ToolCallStep>> rounds = new ArrayDeque<>();
        private final List<List<Message>> seenRounds = new ArrayList<>();

        ScriptedDecider decide(List<ToolCallStep> steps) {
            rounds.add(steps);
            return this;
        }

        @Override
        public List<ToolCallStep> nextSteps(String sessionId, List<Message> messages, List<ToolCallback> callbacks) {
            seenRounds.add(messages);
            return rounds.isEmpty() ? List.of() : rounds.poll();
        }
    }

    /** 记账桩 — 按序收集内核上报的事件，断言循环结局与故障哨兵的记账分界。 */
    private static final class RecordingListener implements ToolLoopListener {

        private final List<String> events = new ArrayList<>();

        @Override
        public void recordLoop(ToolLoopOutcome outcome, int rounds) {
            events.add("loop:" + outcome.getTag() + ":" + rounds);
        }

        @Override
        public void recordLoopFailure() {
            events.add("loop:error");
        }

        @Override
        public void recordTool(String toolName, long latencyMs) {
            events.add("tool:" + toolName);
        }
    }

    private static class RecordingHandler implements ChatStreamHandler {

        final List<ToolCallStepView> steps = new ArrayList<>();
        final List<ToolLoopOutcomeView> outcomes = new ArrayList<>();

        @Override
        public void onStep(ToolCallStepView step) {
            steps.add(step);
        }

        @Override
        public void onLoopOutcome(ToolLoopOutcomeView outcome) {
            outcomes.add(outcome);
        }

        @Override
        public void onToken(String token) {}

        @Override
        public void onSources(List<ChatSource> sources) {}

        @Override
        public void onDone(String fullAnswer) {}

        @Override
        public void onError(String message) {}
    }

    /** 最小工具桩 — 固定观察返回；failure 非空时抛出，验证执行异常收敛成失败观察。 */
    private static ToolCallback tool(String name, @Nullable String observation, @Nullable RuntimeException failure) {
        ToolDefinition definition = ToolDefinition.builder()
                .name(name)
                .description("桩工具")
                .inputSchema("{}")
                .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                if (failure != null) {
                    throw failure;
                }
                return observation;
            }
        };
    }

    private static ToolCallback tool(String name, String observation) {
        return tool(name, observation, null);
    }

    private static ToolCallStep step(String id, String tool) {
        var rawCall = new AssistantMessage.ToolCall(id, "function", tool, "{\"thought\":\"理由\"}");
        return new ToolCallStep(tool, "理由", null, rawCall.arguments(), rawCall);
    }

    /** 规格底座 — 各测试按需覆盖 maxRounds / budgetExhausted / deadlineExceeded / fallback / handler。 */
    private ToolLoopKernel.Spec.SpecBuilder base(
            RoundPlanner decider, List<ToolCallback> callbacks, ToolLoopListener listener) {
        return ToolLoopKernel.Spec.builder()
                .systemPrompt("system")
                .firstUserMessage("question")
                .toolCallbacks(callbacks)
                .maxRounds(3)
                .roundDecider(decider)
                .budgetExhausted(() -> false)
                .deadlineExceeded(() -> false)
                .decisionFailedFallback(() -> {})
                .sessionId("s-1")
                .userId("u-1")
                .listener(listener);
    }

    private ToolLoopKernel kernel() {
        return new ToolLoopKernel(tracePort, () -> "trace-1", ObservationRegistry.NOOP);
    }

    private List<ToolCallStepTrace> traces() {
        var captor = ArgumentCaptor.forClass(ToolCallStepTrace.class);
        verify(tracePort, atLeastOnce()).record(captor.capture());
        return captor.getAllValues();
    }

    // ── 四条出口 ──

    @Test
    @DisplayName("finish 收敛轮 — 不执行工具、trace 记 0 延迟成功步，结局照常记账并推 SSE")
    void finishRoundSkipsExecution() {
        var decider = new ScriptedDecider().decide(List.of(step("c-1", "finish")));
        var listener = new RecordingListener();
        var handler = new RecordingHandler();

        var result = kernel().run(base(decider, List.of(), listener)
                .streamHandler(handler)
                .build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.FINISHED);
        assertThat(result.rounds()).isEqualTo(1);
        assertThat(result.toolPath()).containsExactly("finish");
        var trace = traces().getFirst();
        assertThat(trace.stepIndex()).isEqualTo(1);
        assertThat(trace.tool()).isEqualTo("finish");
        assertThat(trace.latencyMs()).isZero();
        assertThat(trace.success()).isTrue();
        assertThat(trace.observation()).isNull();
        assertThat(listener.events).containsExactly("loop:finished:1");
        assertThat(handler.outcomes).hasSize(1);
        assertThat(handler.steps).hasSize(1);
    }

    @Test
    @DisplayName("轮数用尽 — 跑满 maxRounds 后从 step_limit 出口收口，已执行工具照常记账")
    void roundLimitExitsDegraded() {
        var decider =
                new ScriptedDecider().decide(List.of(step("c-1", "tool_a"))).decide(List.of(step("c-2", "tool_a")));
        var listener = new RecordingListener();

        var result = kernel().run(base(decider, List.of(tool("tool_a", "观察")), listener)
                .maxRounds(2)
                .build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.ROUND_LIMIT);
        assertThat(result.rounds()).isEqualTo(2);
        assertThat(result.toolPath()).containsExactly("tool_a", "tool_a");
        assertThat(listener.events).containsExactly("tool:tool_a", "tool:tool_a", "loop:step_limit:2");
    }

    @Test
    @DisplayName("预算耗尽 — 首轮不问预算（round > 1 才检查），第二次检查命中即从 budget_or_deadline 出口收口")
    void budgetExitSkipsFirstRoundCheck() {
        var decider = new ScriptedDecider().decide(List.of(step("c-1", "tool_a")));
        var listener = new RecordingListener();
        AtomicInteger checks = new AtomicInteger();

        var result = kernel().run(base(decider, List.of(tool("tool_a", "观察")), listener)
                .budgetExhausted(() -> checks.incrementAndGet() > 0)
                .build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.BUDGET_OR_DEADLINE);
        assertThat(result.rounds()).isEqualTo(1);
        assertThat(checks.get()).isEqualTo(1);
        assertThat(listener.events).containsExactly("tool:tool_a", "loop:budget_or_deadline:1");
    }

    @Test
    @DisplayName("墙钟截止 — 首轮不问截止，第二次检查命中即从 budget_or_deadline 出口收口，已执行工具照常记账")
    void deadlineExitSkipsFirstRoundCheck() {
        var decider = new ScriptedDecider().decide(List.of(step("c-1", "tool_a")));
        var listener = new RecordingListener();
        AtomicInteger checks = new AtomicInteger();

        var result = kernel().run(base(decider, List.of(tool("tool_a", "观察")), listener)
                .deadlineExceeded(() -> checks.incrementAndGet() > 0)
                .build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.BUDGET_OR_DEADLINE);
        assertThat(result.rounds()).isEqualTo(1);
        assertThat(checks.get()).isEqualTo(1);
        assertThat(listener.events).containsExactly("tool:tool_a", "loop:budget_or_deadline:1");
    }

    @Test
    @DisplayName("末轮提示 — 只在最后一轮决策前追加一条 user 提示，前面消息逐字不变")
    void lastRoundReminderIsAppendedBeforeFinalDecision() {
        var decider =
                new ScriptedDecider().decide(List.of(step("c-1", "tool_a"))).decide(List.of(step("c-2", "finish")));
        var tools = List.of(tool("tool_a", "观察"), tool("finish", "finish"));

        var result = kernel().run(base(decider, tools, new RecordingListener())
                .maxRounds(2)
                .build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.FINISHED);
        // 首轮只有固定的 system + user；末轮在「assistant tool_calls + tool 观察」之后再追加一条 user 提示
        assertThat(decider.seenRounds.get(0)).hasSize(2);
        List<Message> lastRound = decider.seenRounds.get(1);
        assertThat(lastRound).hasSize(5);
        assertThat(lastRound.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(lastRound.get(1)).isInstanceOf(UserMessage.class);
        assertThat(lastRound.get(4)).isInstanceOf(UserMessage.class);
        assertThat(lastRound.get(4).getText()).contains("最后一轮").contains("finish");
    }

    @Test
    @DisplayName("决策失败 — 空步骤触发 decision_failed 出口，注入的降级动作执行、轮数为 0")
    void decisionFailedRunsFallback() {
        var decider = new ScriptedDecider();
        var listener = new RecordingListener();
        AtomicBoolean fallbackRan = new AtomicBoolean();

        var result = kernel().run(base(decider, List.of(), listener)
                .decisionFailedFallback(() -> fallbackRan.set(true))
                .build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.DECISION_FAILED);
        assertThat(result.rounds()).isZero();
        assertThat(result.toolPath()).isEmpty();
        assertThat(fallbackRan).isTrue();
        assertThat(listener.events).containsExactly("loop:decision_failed:0");
    }

    // ── 协议与步序 ──

    @Test
    @DisplayName("协议回填 — 一轮多个调用合成一条 assistant tool_calls + 一条 role=tool 观察，下轮决策可见")
    void backfillsToolCallsAndObservationsByProtocol() {
        var decider = new ScriptedDecider()
                .decide(List.of(step("c-1", "tool_a"), step("c-2", "tool_b")))
                .decide(List.of(step("c-3", "finish")));
        var tools = List.of(tool("tool_a", "观察A"), tool("tool_b", "观察B"), tool("finish", "finish"));

        kernel().run(base(decider, tools, new RecordingListener()).build());

        List<Message> secondRound = decider.seenRounds.get(1);
        assertThat(secondRound).hasSize(4);
        assertThat(secondRound.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(secondRound.get(1)).isInstanceOf(UserMessage.class);
        var assistant = (AssistantMessage) secondRound.get(2);
        assertThat(assistant.getToolCalls())
                .extracting(AssistantMessage.ToolCall::id)
                .containsExactly("c-1", "c-2");
        var responses = ((ToolResponseMessage) secondRound.get(3)).getResponses();
        assertThat(responses).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("c-1", "c-2");
        assertThat(responses)
                .extracting(ToolResponseMessage.ToolResponse::responseData)
                .containsExactly("观察A", "观察B");
    }

    @Test
    @DisplayName("步序跨轮连续 — 一轮内并行调用各占一步，finish 轮接着编号；trace 带归属与兜底 traceId")
    void stepIndexIsContinuousAcrossRounds() {
        var decider = new ScriptedDecider()
                .decide(List.of(step("c-1", "tool_a"), step("c-2", "tool_b")))
                .decide(List.of(step("c-3", "finish")));
        var tools = List.of(tool("tool_a", "A"), tool("tool_b", "B"), tool("finish", "finish"));
        var handler = new RecordingHandler();

        kernel().run(base(decider, tools, new RecordingListener())
                .streamHandler(handler)
                .build());

        var recorded = traces();
        assertThat(recorded).extracting(ToolCallStepTrace::stepIndex).containsExactly(1, 2, 3);
        assertThat(recorded).extracting(ToolCallStepTrace::tool).containsExactly("tool_a", "tool_b", "finish");
        assertThat(recorded).allSatisfy(trace -> {
            assertThat(trace.traceId()).isEqualTo("trace-1");
            assertThat(trace.sessionId()).isEqualTo("s-1");
            assertThat(trace.userId()).isEqualTo("u-1");
        });
        assertThat(handler.steps).extracting(ToolCallStepView::step).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("finish 与其它调用同轮 — 兄弟先执行、finish 最后收敛，toolPath 保持模型给出的顺序")
    void finishWithSiblingsExecutesSiblingsFirst() {
        var decider = new ScriptedDecider()
                .decide(List.of(step("c-1", "tool_a"), step("c-2", "finish"), step("c-3", "tool_b")));
        var tools = List.of(tool("tool_a", "A"), tool("tool_b", "B"), tool("finish", "finish"));

        var result = kernel().run(base(decider, tools, new RecordingListener()).build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.FINISHED);
        assertThat(result.toolPath()).containsExactly("tool_a", "tool_b", "finish");
    }

    // ── 失败观察 ──

    @Test
    @DisplayName("未知工具 — 收敛成带可用清单的失败观察回填，循环继续到下一轮而不是被打死")
    void unknownToolBecomesFailureObservation() {
        var decider = new ScriptedDecider()
                .decide(List.of(step("c-1", "no_such_tool")))
                .decide(List.of(step("c-2", "finish")));
        var tools = List.of(tool("tool_a", "A"), tool("finish", "finish"));

        var result = kernel().run(base(decider, tools, new RecordingListener()).build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.FINISHED);
        var first = traces().getFirst();
        assertThat(first.success()).isFalse();
        assertThat(first.observation()).contains("未知工具 no_such_tool").contains("tool_a");
    }

    @Test
    @DisplayName("工具执行异常 — 异常消息收敛成失败观察回填，模型可据此换参数重试")
    void toolExceptionBecomesFailureObservation() {
        var decider =
                new ScriptedDecider().decide(List.of(step("c-1", "tool_a"))).decide(List.of(step("c-2", "finish")));
        var tools = List.of(tool("tool_a", null, new IllegalStateException("行情库连接失败")), tool("finish", "finish"));

        var result = kernel().run(base(decider, tools, new RecordingListener()).build());

        assertThat(result.outcome()).isEqualTo(ToolLoopOutcome.FINISHED);
        assertThat(traces().getFirst().observation()).contains("行情库连接失败");
    }

    // ── 记账分界 ──

    @Test
    @DisplayName("客户端中断 — step 推送时抛中断异常，原样上抛且不记任何循环结局（刷新不虚高降级率）")
    void clientAbortRethrownWithoutErrorMetric() {
        var decider = new ScriptedDecider().decide(List.of(step("c-1", "tool_a")));
        var listener = new RecordingListener();
        var handler = new RecordingHandler() {
            @Override
            public void onStep(ToolCallStepView step) {
                throw new ChatStreamAbortedException(new IOException("broken pipe"));
            }
        };

        assertThatThrownBy(() -> kernel().run(base(decider, List.of(tool("tool_a", "A")), listener)
                        .streamHandler(handler)
                        .build()))
                .isInstanceOf(ChatStreamAbortedException.class);
        // 工具步在推送前已执行完，工具级记账照留；中断掐掉的是循环结局（recordLoop / recordLoopFailure 都不到）
        assertThat(listener.events).containsExactly("tool:tool_a");
    }

    @Test
    @DisplayName("基础设施故障穿透 — 决策抛出 RuntimeException，记 error 哨兵后原样上抛")
    void infrastructureFailureCountsErrorOutcome() {
        RoundPlanner failing = (sessionId, messages, callbacks) -> {
            throw new IllegalStateException("redis down");
        };
        var listener = new RecordingListener();

        assertThatThrownBy(() -> kernel().run(base(failing, List.of(), listener).build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("redis down");
        assertThat(listener.events).containsExactly("loop:error");
    }
}
