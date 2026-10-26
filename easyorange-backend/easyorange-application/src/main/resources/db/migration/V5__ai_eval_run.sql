-- ===================================================================
-- 评估结果落库 —— Grafana「Judge 均分趋势」不再查询不存在的 judge_score 列。
-- 四条门禁（生成分 / 评审覆盖率 / hit@5 / 路由准确率）每次跑批各写一行。
-- ===================================================================
CREATE TABLE `eo_ai_eval_run` (
    `id` VARCHAR(36) NOT NULL COMMENT '主键 UUID v7',
    `run_id` VARCHAR(36) NOT NULL COMMENT '一次评测批次 ID（同一批四条门禁共用一个）',
    `scope` VARCHAR(32) NOT NULL COMMENT '评测范围 chat/retrieval/routing/listing-routing',
    `metric` VARCHAR(32) NOT NULL COMMENT '指标键 generation_score/generation_coverage/hit_at_5/routing_accuracy',
    `value` DECIMAL(8,4) NOT NULL COMMENT '指标值（分数 / 比率）',
    `sample_size` INT NOT NULL DEFAULT 0 COMMENT '样本量',
    `baseline` DECIMAL(8,4) NULL COMMENT '门禁基线 / 下限',
    `passed` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否通过门禁 1/0',
    `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_eo_ai_eval_run_run` (`run_id`),
    KEY `idx_eo_ai_eval_run_metric_time` (`metric`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI 评估批次结果（Judge 分数 / 检索 / 路由门禁趋势）';
