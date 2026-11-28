# ADR 0013 — 两条 AI 主线共用工具循环内核（机制共享、口径注入）

- **状态**：接受
- **日期**：2026-10-28
- **决策者**：后端架构
- **标签**：`ai` `agent` `orchestration` `code-sharing`

---

## 上下文（Context）

`easyorange-ai` 内两条业务主线都需要多步工具循环（ReAct）：买家「对话式找货」与卖家「发布助手」。卖家链路接入时面临选择：循环机制写第二份，还是收成共享实现。

两条链路的**机制**完全同构：逐轮「决策 → 工具 → 观察」；四条出口（预算耗尽 / 决策失败 / finish 收敛 / 轮数用尽）；原生 tool calling 的协议回填（`assistant tool_calls` + `role=tool` 逐条对应）；步序跨轮连续的步级 trace 与 SSE 步事件；`toolPath` 供路由准确率评估对照金标准集。

两条链路的**口径**全部不同：首轮上下文怎么拼、工具面挂什么（7 个与 5 个 `@Tool`）、决策记账落哪个预算场景、决策失败的降级动作（chat 按原始问题补检索一次，listing 有意 no-op——失败态即「行情缺失留卖家」）、指标命名空间（`easyorange.ai.chat.*` 与 `easyorange.ai.listing.*`）、流式与非流式。

约束与张力：

- 循环控制权必须留在自己手里：轮首预算检查、三条降级出口、步序 trace 都要在循环体里，框架托管循环只有调用次数上限，给不了这些点
- 机制写两份的代价不只是重复代码：四条出口与降级语义各自演化后，两条主线的降级率、轮数分布不可比，评估对照失效
- 与 [ADR-0006](0006-module-decoupling-port-adapter-acl.md) 的表面冲突：0006 在模块粒度「拒绝共享内核」，此处却要共享——需要划清两者边界

## 决策（Decision）

**循环机制沉淀为 [ToolLoopKernel](../../easyorange-backend/easyorange-ai/src/main/java/com/cartethyia/easyorange/ai/application/toolcall/ToolLoopKernel.java)，两条链路共用同一实现；链路差异全部经 `Spec` 注入，内核不认业务语义。**

职责切分：

- **内核只持机制**：for 循环与四条出口、协议回填（`ToolLoopTranscript`）、按名分发与失败观察收敛（`ToolDispatcher`）、步级 trace / SSE / `toolPath`、trace_id 取 OTel 上下文兜底自生成
- **链路编排器只持口径**：[ChatToolLoop](../../easyorange-backend/easyorange-ai/src/main/java/com/cartethyia/easyorange/ai/application/chat/ChatToolLoop.java) 与 [AutoListingAppService](../../easyorange-backend/easyorange-ai/src/main/java/com/cartethyia/easyorange/ai/application/listing/AutoListingAppService.java) 各自组装首轮上下文、工具面、决策函数（`RoundPlanner` 绑定记账场景后交内核）、预算判定、决策失败降级、用户 / 会话归属、流式回调与指标实现；链路包之间互不引用
- **埋点属于链路不属于编排**：指标名与 tag 契约由各链路的 `ToolLoopListener` 实现自持，共用 `ToolLoopMetrics` 的注册形状只换命名空间
- **`Spec` 经 builder 按名装配**：两组相邻同型 String（systemPrompt / firstUserMessage、sessionId / userId）位置传参写反能编译，加字段也不该强迫调用点数位置

**工具面按确定性边界分层：模型只决定「选哪个、还要不要继续」，算数不进模型。**

- `market_price_stats` / `compare_products` 是零模型计算（行情聚合 / 逐维字段比对），做成工具而不让模型口算——结果可断言、换模型不变，模型只负责调用顺序与是否收敛
- 反过来，一次调用能答的任务不进循环；搜索 / 订单等确定性链路走 REST，不套编排
- 拒绝把确定性计算写进 prompt 让模型口算（不可复现、无法断言、按 token 计费）；工具面的读写分级与写路径边界见 [架构参考「AI 工具面与权限边界」](../agents/架构参考.md#ai-工具面与权限边界)

与 ADR-0006 的边界：0006 拒绝的是**跨模块**共享领域实现细节（DO / Mapper 让模块边界退化为包边界）；本决策共享的是**同模块内**两条能力包共用的、无业务语义的编排机制，`toolcall` 包单向被链路包引用。两者不矛盾——共享的判据是「共享物是否携带一方的领域语义」。

## 后果（Consequences）

### 正向后果

- 四条出口、协议回填、trace / SSE / toolPath 一份实现；两条主线的降级率与轮数分布同口径可比
- 新链路的循环边际成本 ≈ 一个 `Spec`：listing 侧行情统计改造（2026-10）二十个文件的改动未触 `toolcall` 包一行——边界有效性有实证
- 机制语义由 [ToolLoopKernelTest](../../easyorange-backend/easyorange-ai/src/test/java/com/cartethyia/easyorange/ai/application/toolcall/ToolLoopKernelTest.java) 契约测试直接锁定（不经任何链路编排器），链路测试只测自己的口径

### 负向后果

- 内核契约面宽（`Spec` 十二项）：改内核要同时回归两条链路
- 内核认识 `finish` 字面——「内核不认业务语义」的唯一例外，定位为两条工具面共享的协议词汇（字面同名由测试钉住）
- 复用是框架式控制反转：读链路代码要跳进内核才能看到完整控制流

### 缓解措施

- `Spec` builder 按名装配消位置错配；`ToolLoopKernelTest` 锁四出口 / 回填 / 步序 / 记账分界，内核改动不再只靠买家侧测试间接背书
- `finish` 的辩护口径写进类注释：协议词汇由测试钉住，出现第三条工具面时升级为注入的终止协议

## 备选方案（Alternatives Considered）

- **两条链路各自手写循环**：拒绝——四条出口、协议回填、trace / SSE 各写两遍，降级语义与指标口径必然漂移；省下的只是一个宽 record。
- **模板方法（抽象基类 + 链路子类）**：拒绝——把组合换成继承，测试要跑子类，钩子方法比函数注入更隐式；差异项以 11 个抽象方法摊在继承树上，比宽 record 更难看清。
- **框架托管循环（`ChatClient` 自动工具执行）**：拒绝——框架只给调用次数上限且超限即返回错误文本，轮首预算检查、决策失败降级、步序 trace、轮数上限都拿不回来；`ChatModel.call` 不自动执行工具正是控制权留在编排器的前提（见 [ADR-0008](0008-ai-spring-ai-framework.md)）。
- **图 / 状态机编排引擎（LangGraph4j 一类）**：拒绝——为两条同构链路上编排引擎是负收益；多智能体编排归第二项目（Python LangGraph 经 MCP 消费本仓库工具面），互补轴是编排范式不是语言。

## 备注（Notes）

- 相关 ADR：[0006](0006-module-decoupling-port-adapter-acl.md)（模块级拒绝共享内核——本决策是同模块内的机制共享）、[0008](0008-ai-spring-ai-framework.md)（模型调用框架化、循环控制自持）
- 相关文档：[工程指标「多步工具调用循环」](../工程指标.md)、[领域参考「内核四层名字」](../agents/领域参考.md)、[架构参考「AI 工具面与权限边界」](../agents/架构参考.md#ai-工具面与权限边界)
- 后续演进触发条件：出现第三条链路且循环形状不同（人在环 / 循环内流式生成 / 子 agent 嵌套 / 可恢复执行）；两条链路的出口集合分叉（需要第五种出口）；`Spec` 中某链路专属或恒空字段过半。届时不是复制内核，而是把机制退成库（transcript / dispatcher / trace），各链路自持 for 循环；要做可恢复执行，再把循环状态外化成不可变 state。
- 决策回顾周期：随第三条 AI 链路立项复盘。
