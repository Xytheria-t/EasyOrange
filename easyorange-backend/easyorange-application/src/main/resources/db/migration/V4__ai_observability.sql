-- ===================================================================
-- AI 调用日志补 trace_id / user_id —— 与 OTel trace、工具步轨迹用同一个 id 关联。
-- 新字段可空（历史数据无值），索引只为按 trace 回查。
-- ===================================================================
ALTER TABLE `eo_ai_call_log`
    ADD COLUMN `trace_id` VARCHAR(32) NULL COMMENT 'OTel traceId（Micrometer Tracing 注入 MDC；无 trace 时为空）' AFTER `response_text`,
    ADD COLUMN `user_id` VARCHAR(36) NULL COMMENT '归属用户（评估跑批为空）' AFTER `trace_id`,
    ADD KEY `idx_eo_ai_call_log_trace` (`trace_id`);
