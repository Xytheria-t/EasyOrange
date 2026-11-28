# ADR 索引 — 架构决策记录

> 0000 为模板；索引内文件数见[结构计数](../工程指标.md#结构计数)（0001 / 0003 / 0004 已归档，故目录无独立文件，编号不复用）。
>
> **编号是永久标识，不是阅读顺序**：查某条决策用「编号速查」，系统学习 / 面试准备用「推荐阅读路径」。新增 ADR 只追加编号，不重排。

## 推荐阅读路径（按主题）

> 顺序意图：先底座（ID、事务、边界、消息），再主线（CQRS、AI），最后治理；被问到时再展开演进方案。

1. **ID 与数据建模** — [0011](0011-uuid-v7-primary-key.md)：为什么主键必须先于持久化存在。
2. **事务一致性** — [0007](0007-order-local-tx-over-saga.md)：为什么单库拒绝 Saga；拆库后的预案见 [0010](0010-order-saga-evolution-plan.md)。
3. **模块边界** — [0006](0006-module-decoupling-port-adapter-acl.md)：Port/Adapter 如何把跨模块依赖压到编译期。
4. **消息选型** — [0005](0005-messaging-rabbitmq.md)：为什么队列级 DLQ 让 RabbitMQ 比 Kafka 更贴合。
5. **CQRS 范围** — [0002](0002-cqrs-scope-4-modules.md)：为什么只在这四个模块上 CQRS。
6. **AI 框架化与检索** — [0008](0008-ai-spring-ai-framework.md)、[0012](0012-rag-hybrid-retrieval-rrf.md)：先看模型调用如何统一，再看 RAG 两路召回 + RRF；[0013](0013-shared-tool-loop-kernel.md) 看两条主线如何共用编排内核。
7. **DDD 治理** — [0009](0009-domain-service-placement.md)：为什么领域服务数量不能按模块对齐。

> 时间有限时先读 **0007 → 0008 → 0012 → 0011**，其余按上面的路径补细节。[0010](0010-order-saga-evolution-plan.md) 是唯一「提议」项，不混入现役阅读线。

## 编号速查（全部决策，按编号升序）

| 编号 | 主题 | 状态 | 日期 | 关键结论 |
|------|------|------|------|---------|
| [0001](已替代决策.md#adr-0001) | 订单一致性（历史） | 已替代 → 0007 | 2026-07-14 | Saga 编排 + 反向补偿；单库下补偿与回滚重复，已整体回退 |
| [0002](0002-cqrs-scope-4-modules.md) | CQRS 范围 | 接受 | 2026-07-14 | 仅 product/order/payment/message 四模块上 CQRS，ArchUnit 守卫边界 |
| [0003](已替代决策.md#adr-0003) | AI 集成（历史） | 已替代 → 0008 | 2026-07-14 | 自研 Port/Adapter + 装饰器；框架成熟后成为重复手写代码，已整体替换 |
| [0004](已替代决策.md#adr-0004) | AI 隔离与预算（历史） | 部分已替代 → 0008 | 2026-07-26 | Bulkhead 已删；`@TokenBudget` 日预算仍现役 |
| [0005](0005-messaging-rabbitmq.md) | 消息选型 | 接受 | 2026-07-30 | RabbitMQ（Topic + DLQ）作默认总线，拒绝 Kafka/Pulsar/NATS/Redis Streams |
| [0006](0006-module-decoupling-port-adapter-acl.md) | 模块解耦 | 接受 | 2026-08-08 | 跨模块统一 Port/Adapter + Maven `<optional>` 隔离，拒绝共享内核/微服务化 |
| [0007](0007-order-local-tx-over-saga.md) | 订单一致性 | 接受 | 2026-08-02 | **拒绝 Saga**：单库用「本地单事务 + 分布式锁 + Outbox」，无补偿路径 |
| [0008](0008-ai-spring-ai-framework.md) | AI 框架化 | 接受 | 2026-08-03 | 全面框架化 Spring AI，删除自研 Port/Adapter/指标（Supersedes 0003；0004 的 Bulkhead 部分一并删除） |
| [0009](0009-domain-service-placement.md) | DDD 治理 | 接受 | 2026-08-06 | 领域服务数量是领域性质产物，禁止按数量对齐模块 |
| [0010](0010-order-saga-evolution-plan.md) | 订单一致性（演进） | 提议 | 2026-08-14 | **真 Saga 演进方案**：拆库判据 + 编排 + Outbox 补偿自愈 + 职责边界，触发条件未到不实施 |
| [0011](0011-uuid-v7-primary-key.md) | ID 与数据建模 | 接受 | 2026-09-16 | 全库主键统一 **UUID v7**（应用层生成、DB 不回填），订单号由主键派生；拒绝自增与 Snowflake |
| [0012](0012-rag-hybrid-retrieval-rrf.md) | AI 检索 | 接受 | 2026-09-17 | RAG 改两路独立召回 + RRF 排名融合，删除无效余弦重排与向量回传；语料扩容恢复 hit@5 判别力 |
| [0013](0013-shared-tool-loop-kernel.md) | AI 编排内核 | 接受 | 2026-10-28 | 两条 AI 主线共用 `ToolLoopKernel`：机制共享、链路口径经 `Spec` 注入；机制语义由内核契约测试锁定；工具面按「模型只选择、算数归代码」分层 |

> 日期是决策记录日期；个别条目因补记与编号不完全同序。

## 已替代历史（决策反转链）

反转链：**0001 → 0007**（Saga 整体回退）、**0003 → 0008**（自研 AI 基建整体框架化）、**0004 → 0008**（Bulkhead 删除；`@TokenBudget` 仍现役）。

三份已退出索引的记录压缩归档为一份（只留「当时决策 / 拒绝项 / 今天仍成立的结论」）：[已替代决策.md](已替代决策.md)。

## 工具

- [0000-template.md](0000-template.md) — 新 ADR 模板与编写约定（正文即现状、新增后须同步更新本索引）
