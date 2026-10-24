-- 商品口径命名收尾：V1 本体冻结（迁移不可变，checksum 契约见 DATABASE.md），列注释里残留的
-- 「资产 / 认领方」旧词汇经本迁移对齐。仅注释变更，MODIFY 重述的列定义以 V1 原文逐字保留。
ALTER TABLE `eo_stock_ledger`
    MODIFY COLUMN `product_id` VARCHAR(36) NOT NULL COMMENT '商品 ID';

ALTER TABLE `eo_order`
    MODIFY COLUMN `buyer_id` VARCHAR(36) NOT NULL COMMENT '买家 ID',
    MODIFY COLUMN `seller_id` VARCHAR(36) NOT NULL COMMENT '卖家 ID';

ALTER TABLE `eo_tool_call_step_trace`
    MODIFY COLUMN `tool_input` VARCHAR(512) NULL COMMENT '工具入参（检索词 / 商品 ID）';
