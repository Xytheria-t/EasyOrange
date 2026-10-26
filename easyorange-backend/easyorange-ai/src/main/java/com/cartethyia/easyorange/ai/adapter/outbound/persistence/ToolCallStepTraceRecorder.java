package com.cartethyia.easyorange.ai.adapter.outbound.persistence;

import com.cartethyia.easyorange.ai.application.support.AiMdcContext;
import com.cartethyia.easyorange.ai.domain.model.ToolCallStepTrace;
import com.cartethyia.easyorange.ai.domain.port.ToolCallStepTracePort;
import com.cartethyia.easyorange.common.idgen.IdGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 工具步级轨迹记录器 — 多步工具循环每次工具调用落一条 {@code eo_tool_call_step_trace}（一轮可并行多调用；
 * finish 收敛轮占位一行），作为工具步数 / 步级延迟 p95 两个口径的数据源。
 * <p>
 * 记录失败只告警不抛出：轨迹是观测副产物，绝不能影响对话主链路（与 {@link ModelCallLogRecorder} 同一取向）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ToolCallStepTraceRecorder implements ToolCallStepTracePort {

    private static final String INSERT_SQL = """
            INSERT INTO eo_tool_call_step_trace
                (id, trace_id, session_id, user_id, step_index, tool, tool_input, thought, observation,
                 latency_ms, success, error_msg)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;
    private final IdGenerator idGenerator;

    @Override
    public void record(ToolCallStepTrace trace) {
        try {
            // sessionId 契约上可空（首轮 / 直连 API 不带会话），列 NOT NULL：收敛为匿名桶，步骤轨迹不丢
            String sessionId =
                    trace.sessionId() == null || trace.sessionId().isBlank() ? "anonymous" : trace.sessionId();
            jdbcTemplate.update(
                    INSERT_SQL,
                    idGenerator.generateId(),
                    // 内核正常会传入同一个 OTel traceId；走兜底时仍保证与调用日志可关联
                    trace.traceId() == null || trace.traceId().isBlank() ? fallbackTraceId() : trace.traceId(),
                    sessionId,
                    trace.userId() != null ? trace.userId() : AiMdcContext.userId(),
                    trace.stepIndex(),
                    trace.tool(),
                    truncate(trace.toolInput(), 512),
                    truncate(trace.thought(), 255),
                    truncate(trace.observation(), 512),
                    Math.max(trace.latencyMs(), 0),
                    trace.success() ? 1 : 0,
                    truncate(trace.errorMsg(), 512));
        } catch (Exception e) {
            log.warn(
                    "Tool call step trace record failed (sessionId={}, step={}): {}",
                    trace.sessionId(),
                    trace.stepIndex(),
                    e.getMessage());
        }
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    /** 无 trace 上下文（单测 / 非 HTTP 入口）时补一个 32 位 id，列 NOT NULL 不允许空值。 */
    private static String fallbackTraceId() {
        String traceId = AiMdcContext.traceId();
        return traceId != null && !traceId.isBlank()
                ? traceId
                : java.util.UUID.randomUUID().toString().replace("-", "");
    }
}
