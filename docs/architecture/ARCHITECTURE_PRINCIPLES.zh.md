# Longo 架构与工程原则

[English](ARCHITECTURE_PRINCIPLES.md) | 简体中文

> 状态：规范性\
> 范围：架构所有权、语义准入、实现及发布决策

## 1. 唯一的当前事实

本文定义贯穿运行时的所有权和工程约束。Kernel 与 Harness 契约规定各自领域的具体要求。发布声明须有候选制品的验证支持。

任何文档本身都不授予执行、权限或发布保证。

## 2. 先确定所有者，再设计抽象

引入概念前，应明确它代表的事实、唯一语义所有者、实际相关的精确因果边界，以及能够强制执行该约束的层。名称相同、重复的基础代码、未来可能有用或与其他框架保持对等，都不能确立所有权。

规范拓扑如下：

```text
Product -> Harness -> Causal Kernel

Governance   orthogonal authorization owner
Durable      optional generic durable causal machine
Capability   typed implementation plane
```

- Agent Core 拥有因果状态、确定性归约、occurrence 事实、精确绑定、终态权威及外部不确定性。
- Harness 拥有类型化动态组合、Session 连续性与精确 Step 物化。
- Governance 拥有策略、审批、attestation 和 manifest。
- CompileFlow Durable 拥有通用崩溃恢复、租约、重试/核验及持久 occurrence 机制。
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
- Tool 意图在可执行派发前提交。
- Model 或 WRITE 工作可能已到达外部 I/O 后，超时、取消、含义不明确的传输失败或响应丢失均为 `UNKNOWN`，除非 adapter 能证明已知失败。
- 自动 replay 永远不得掩盖 `UNKNOWN`。
- Provider 可见的声明和实际执行绑定在整个 occurrence 中保持精确一致。
- `EffectKind` 只描述有意的外部修改：`READ_ONLY` 或 `WRITE`。它不意味着纯度、幂等、重试安全、策略、审批或恢复。
- Session 保留对话因果关系，不是持久外部效果恢复的权威事实。
- 固定因果事实使用类型化字段和封闭枚举，而不是保留 metadata key。Tool 结果的 identity/outcome/disposition/error 和终态 Run failure 均为类型化；`AgentResult` 不提供开放的 metadata 权威面。

## 5. 组合原则

**Step 前动态，Step 后精确。** 发现、选择和投影在物化前可以动态变化。`HarnessStepSnapshot` 为因果 Step 冻结精确 Provider、options、conversation、Tool bindings、problems、generation evidence 和 digest。此后不得通过环境查找静默替换这些事实。

**冻结证据，而不是环境权限。** Durable 恢复固定精确历史 binding 和 occurrence 恢复证据。不从名称、`READ_ONLY`、metadata、当前 Host 状态或新 runtime generation 推断重试安全。

Harness 扩展点保持具体、类型化。不提供通用 middleware onion、`PluginContext`、service registry、authority registry 或任意 Tool 改写路径。

**注解不是权威。** `Agent.metadata` 是有界应用注解 map，不进入规范 Agent contract digest，不能授予执行权。Tool 声明不暴露开放 metadata map：当前没有 Provider adapter 为其提供端到端语义投影。未来 Provider 特有功能必须使用类型化 capabilities/options 和规范请求证据。工作区根身份属于 Product/application execution binding，而非 Agent 注解。

**Durable finalization 是 Effect 后接归约。** 调用外部 `FinalizationGate` 前冻结已校验的最终 candidate。Gate 调用是 manual-recovery Effect，持久化其封闭 decision；随后可重放 reducer 无环境 I/O 地应用 `ACCEPT`、`CONTINUE` 或 `REJECT`。`CONTINUE` 提交 candidate 与 Runtime-owned feedback 并回到干净的下一 Step 边界。超时或失败不能伪造 decision。

## 6. 工程原则

深入推理，实施最简单的完整设计。优先采用一个所有者、一份事实、一条路径。新增类型前复用已有精确边界。大型高内聚类是审查热点，而非按行数机械拆分的违规项。

每次架构或 API 变更都要单独执行减法审查：

- 删除没有当前稳定消费者的概念；
- 删除重复路径与无意义的 catch/rethrow 基础代码；
- 第一次 Supported 冻结前移除兼容垫片；
- 拒绝推测性的 map、registry、factory 与通用值模型；
- 只有可执行因果或产品证据要求时才保留复杂度。

性能变更需要测量。Durable 晋级需要崩溃、租约、响应丢失、核验、历史 binding 和保留证据；增加原语不能替代证据。

封闭的版本化记录在自己的兼容性 Ring 拒绝未知字段、小数整数、溢出和隐式类型转换。开放的应用/Provider metadata 保持开放；此规则不引入通用 parser 框架。载体的 `toString()` 输出仅暴露身份、计数和是否存在，不得泄露 Prompt、Tool 参数/结果、结构化输出或 metadata 值。跨语言开放 event payload 由 Java 生成的 golden fixture 和真实 Client parser 保护，而不是单体 event union。

## 7. 冻结与发布门禁

- 所有权和拓扑闭合后，架构可以冻结。
- 因果不一致及 UNKNOWN 竞态达到完整可执行证明后，Core 语义才冻结。
- Public API 只有在减法审查并重新生成同 revision API baseline 后才冻结。
- Durable 保持 Preview，直到故障矩阵能在声称的存储/运行时边界上实际执行。
- Release Ready 要求完整 Maven Wrapper、干净的确定性源码归档、无 AppleDouble/构建/依赖/秘密残留，并且测试证据、SBOM 与制品摘要绑定同一源码 revision。

功能数量、文档标签、版本号或架构审查文字都不能使门禁晋级；只有证据可以。
