# Longo 架构与工程原则

[English](ARCHITECTURE_PRINCIPLES.md) | 简体中文

> 状态：规范性\
> 范围：架构所有权、语义准入、实现及发布决策

## 1. 单一事实来源

本文定义贯穿运行时的所有权和工程约束。Kernel 与 Harness 契约规定各自领域的具体要求。发布声明须有候选制品的验证支持。

文档本身不能授予执行权限，也不能证明某项执行或发布保证已经成立。

## 2. 先确定所有者，再设计抽象

引入新概念前，应明确它描述什么事实、由谁唯一负责、在哪个因果边界生效，以及哪一层能够实施约束。名称相同、存在重复代码、将来可能有用，或其他框架提供了类似功能，都不足以决定它的归属。

规范拓扑如下：

```text
Product -> Harness -> Causal Kernel

Governance   orthogonal authorization owner
Durable      optional generic durable causal machine
Capability   typed implementation plane
```

- Agent Core 负责因果状态、确定性归约、操作发生事实（occurrence）、精确执行绑定、权威终态及外部结果的不确定性。
- Harness 负责类型明确的动态能力组合、会话连续性，以及为每个 Step 确定精确的执行内容。
- Governance 负责策略、审批、证明记录（attestation）和清单（manifest）。
- CompileFlow Durable 负责通用崩溃恢复、租约、重试、结果核验，以及持久化操作发生事实的机制。
- Product/Host 拥有 Profile、凭据、沙箱、工作区、UI 和应用资源。

## 3. 内核准入条件

新增 Kernel 概念必须同时满足以下四个条件：

1. **通用性**：几乎所有正确的 Agent runtime 都需要它。
2. **因果性**：省略它会破坏执行事实或安全性。
3. **不可上移**：Harness、Host、adapter 或 decorator 无法在相同的精确边界实施该约束。
4. **稳定性**：其语义很可能在未来五年保持稳定。

任意条件不成立，该概念都应留在 Kernel 外。Preview 状态不意味着可以冻结推测性的通用接口。

## 4. 因果原则

- 终态 `ModelResponse` 是权威事实；流式片段仅为暂态。
- 实际派发工具前，必须先提交工具调用意图。
- 模型调用或 `WRITE` 操作一旦可能已到达外部系统，超时、取消、含义不明确的传输失败或响应丢失都应判为 `UNKNOWN`，除非适配器能够证明它属于已知失败。
- 不得通过自动重放掩盖 `UNKNOWN`。
- Provider 可见的声明和实际执行绑定在整个 occurrence 中保持精确一致。
- `EffectKind` 只描述有意的外部修改：`READ_ONLY` 或 `WRITE`。它不意味着纯度、幂等、重试安全、策略、审批或恢复。
- 会话保留对话的因果关系，但不是持久恢复外部操作时认定其结果的权威记录。
- 固定因果事实使用类型化字段和封闭枚举，而不是保留 metadata key。Tool 结果的 identity/outcome/disposition/error 和终态 Run failure 均为类型化；`AgentResult` 不提供开放的 metadata 权威面。

## 5. 组合原则

**Step 前动态，Step 后精确。** 发现、选择和投影在物化前可以动态变化。`HarnessStepSnapshot` 为因果 Step 冻结精确 Provider、options、conversation、Tool bindings、problems、generation evidence 和 digest。此后不得通过环境查找静默替换这些事实。

**冻结证据，而不是环境权限。** Durable 恢复固定精确历史 binding 和 occurrence 恢复证据。不从名称、`READ_ONLY`、metadata、当前 Host 状态或新 runtime generation 推断重试安全。

Harness 扩展点保持具体、类型化。不提供通用 middleware onion、`PluginContext`、service registry、authority registry 或任意 Tool 改写路径。

**注解不是权威。** `Agent.metadata` 是有界应用注解 map，不进入规范 Agent contract digest，不能授予执行权。Tool 声明不暴露开放 metadata map：当前没有 Provider adapter 为其提供端到端语义投影。未来 Provider 特有功能必须使用类型化 capabilities/options 和规范请求证据。工作区根身份属于 Product/application execution binding，而非 Agent 注解。

**Durable 最终结果检查先保存原观察，再应用决定。** 调用外部 `FinalizationGate` 前冻结已校验的候选结果，按原 Effect 标识保存决定，再应用 `ACCEPT`、`CONTINUE` 或 `REJECT`，不发起新的外部 I/O。`CONTINUE` 提交候选结果与运行时反馈，然后开始下一 Step。恢复可以核对原回执，读取已保存结果或观察，不再次调用检查；证据缺失时保持未知。超时或失败不能凭空产生决定。

## 6. 工程原则

充分分析问题，采用能够完整解决问题的最简单设计。优先让每项事实由一个模块负责，只保留一份权威记录和一条实现路径。新增类型前，先考虑复用已有的明确边界。大型高内聚类需要重点审查，但不应仅按代码行数机械拆分。

每次架构或 API 变更完成后，都要再检查哪些设计可以删除或简化：

- 删除没有当前稳定消费者的概念；
- 删除重复路径与无意义的 catch/rethrow 基础代码；
- 首次冻结正式支持的接口前，移除临时兼容层；
- 拒绝推测性的 map、registry、factory 与通用值模型；
- 只有可执行因果或产品证据要求时才保留复杂度。

性能变更需要测量。Durable 晋级需要崩溃、租约、响应丢失、核验、历史 binding 和保留证据；增加原语不能替代证据。

封闭的版本化记录必须在各自兼容性层级拒绝未知字段、整数位置出现的小数、溢出和隐式类型转换。开放的应用/Provider metadata 保持开放；此规则不引入通用 parser 框架。载体的 `toString()` 输出仅暴露身份、计数和是否存在，不得泄露 Prompt、Tool 参数/结果、结构化输出或 metadata 值。跨语言开放事件载荷通过 Java 生成的基准样例和真实客户端解析器验证，而不是采用一个包罗所有事件的联合类型。

## 7. 冻结与发布门禁

- 模块职责归属和依赖关系明确后，架构才可以冻结。
- 因果一致性及 `UNKNOWN` 相关竞态得到完整、可执行的验证后，才能冻结 Core 语义。
- 公共 API 只有在完成简化审查、重新生成同一源码版本的 API 基线后才可冻结。
- Durable 保持 Preview，直到故障矩阵能在声称的存储/运行时边界上实际执行。
- Release Ready 要求完整 Maven Wrapper、干净的确定性源码归档、无 AppleDouble/构建/依赖/秘密残留，并且测试证据、SBOM 与制品摘要绑定同一源码 revision。

功能数量、文档标签、版本号或架构审查说明都不能代替验证证据；只有证据达到要求，才能通过相应的发布门禁。
