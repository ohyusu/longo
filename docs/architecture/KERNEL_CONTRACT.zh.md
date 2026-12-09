# Longo 内核契约

[English](KERNEL_CONTRACT.md) | 简体中文

> 状态：规范性
> 工程原则：[架构与工程原则](ARCHITECTURE_PRINCIPLES.zh.md)
> 架构来源：[Longo 架构](LONGO_ARCHITECTURE.zh.md)

## 使命

内核是一套小而明确、不依赖具体模型提供方的因果契约，由受支持的执行宿主实现。发行版还提供一个采取保守策略的进程内参考解释器。它将不可直接信任的终态模型响应处理为完整、有序的工具结果记录，或一个经准入检查确认的权威最终答案。

它不是 Agent 平台、Session Host、策略引擎、工作流引擎、插件运行时或产品执行器。

契约规定执行过程中哪些条件必须始终成立。`AgentLoopRunner` 的顺序循环、工具批处理、队列策略、状态阶段、执行器及校验算法，是当前参考解释器实现这些条件的方式。这些机制本身并不是契约要求。

## 契约不变量

每个受支持的解释器**必须**保留：

1. 终态 `ModelResponse` 的权威性：暂态流式观察不是权威模型事实；
2. 模型终态采用封闭的状态集合，无法确认合法性时拒绝处理；
3. 消息和每次外部操作（occurrence）具有稳定标识；等待结算、已结算及结果未知的事实都不得丢失或成为无法关联的孤立记录；
4. 在整个权威操作生命周期内，声明契约与实际执行绑定精确一致；
5. 权威 Tool 派发前以及成功输出或最终准入前的契约校验；
6. 拒绝不完整、截断、非法或含义不明确的权威调用；
7. 区分可能改变外部有意义状态的操作和不以此为意图的操作；
8. 准确区分可能已经派发的操作，保守判定 `UNKNOWN`，不得通过重放掩盖不确定性；
9. deadline、取消、Host 硬边界、occurrence 签发/结算、进程内控制接纳与最终权威的线性化；
10. 一个精确的派发前 Tool 准入边界、一个最终准入边界和一个权威最终结果；
11. 不改变执行事实的有界被动观察。

当前同步 Tool API 将不变量 3 投影为下一次 Provider turn 前完整、有序的 ToolCall/ToolResult 批次。这对 `AgentLoopRunner`、当前 Session 物化和当前 Durable lowering 仍是强制要求。更深层的原则是明确 occurrence 生命周期且不丢失事实；未来异步解释器需要显式的 `PENDING` 代数和新的 conformance 证据，而不是原地弱化当前对话记录。

`READ_ONLY` 仅表示“不以改变有实际意义的外部状态为意图”，并不代表纯函数、确定性、幂等、免费、并发安全或可以重放。

当前 `READ_ONLY | WRITE` 枚举是 0.1 版本对外部状态修改的最小分类；Java 枚举值的数量本身并不是不可改变的因果原则。

## 契约与经过验证的机制

当前参考解释器有意使用一个顺序 Provider 循环、完整批次 preflight 与 settlement、固定 steering/follow-up 边界、有界 semaphore、replay publisher、JSON Schema 校验以及 `AgentLoopState.Phase`。这些是受支持的实现/兼容性选择，而不是每个未来解释器的要求。

以终态为权威并不意味着永远禁止推测执行。未来解释器只有在推测工作本身不产生权威事实、可以丢弃、有独立的资源上限且已获授权，并且在终态确认前不会实际修改有意义的外部状态时，才可以进行推测执行。当前参考解释器不采用这种机制。

替代的并行、异步、推测式或事件驱动解释器**必须**先通过独立属性/差分测试、非法输入用例、边界故障注入、取消/deadline/control 竞态、UNKNOWN/no-replay 检查、身份/生命周期检查，以及在声称持久能力时的崩溃矩阵。只有随后才允许用 Product 证据比较任务质量、延迟、token/成本或资源使用。当前不选择通用 Interpreter SPI。

## 规范性非目标

Kernel **不得**拥有或命名：

- Session 持久化、历史物化、压缩、memory 或 RAG；
- Context 发现或安全分类体系；
- Skills、MCP、A2A、远端 Agent、沙箱、工作区、浏览器、终端或 LSP；
- 风险、策略、审批、attestation、manifest 或 guardrail 框架；
- 幂等、重试、核验、补偿或崩溃恢复；
- Provider 发现、凭据、路由或 fallback；
- graph/planner/task-manager、后台任务或分布式所有权；
- plugin、middleware、DI、service-registry、profile、bundle 或 scope-tree runtime。

可选层术语**不得**出现在 Kernel 公共终止枚举、event-code 所有权或值对象中。领域细节属于拥有该领域的模块的有界 reason code 或 result。

## 扩展规则

概念只有同时满足以下条件才可进入 Kernel：

1. 通用性：几乎所有正确的 Agent runtime 都需要它。
2. 因果性：省略它会破坏执行事实或安全性。
3. 不可上移：Harness、Host、adapter 或 decorator 无法在同一精确边界实施它。
4. 稳定性：语义很可能在未来五年保持稳定。

当前只接纳两个窄外部 gate，具有不同的 decision 代数：

1. Tool-admission gate：在精确 binding、schema/闭包校验和 Kernel limit reservation 后，但在意图提交及任何可执行 handler 派发前，返回 `ACCEPT` 或 `REJECT`；
2. finalization gate：针对模型给出的最终候选结果，在本地结果及 schema 校验后、最终提交前返回 `ACCEPT`、`CONTINUE` 或 `REJECT`。显式结束 Run 的工具走独立的工具结果准入路径。

`CONTINUE` 不改写 candidate。Runtime 在现有 Run limits 下原子提交该 candidate 及有界的 Runtime-owned feedback，并开始新物化的 Step。

在 Durable Host 中，调用准入检查前冻结已校验的候选结果。当前实现按原 Effect 标识先保存观察记录，再应用检查决定。恢复时读取原结果，或核对已保存的原观察，不再次调用准入检查。如果两种记录都不存在，结果保持未知。检查对象本身不持久化；超时、失败或取消不能凭空产生决定。归约不发起新的外部 I/O。详见[Durable 一致性验证](../reference/DURABLE_CONFORMANCE.zh.md)。

每个准入位置最多接纳一个由宿主装配的检查器（gate）。检查器不得改写事实、调用工具、替换执行绑定或形成中间件调用链。其契约不含策略、审批、风险、guardrail 或 Extension 术语。返回 null、未分类的检查异常或检查超时按宿主边界失败处理；已受理的取消保留取消语义。两种情况均不允许派发工具或采用最终结果。

## 失败原则

模型调用或 `WRITE` 工具一旦可能已经开始执行，未分类的异常、超时、取消或含义不明确的终止信号**必须**判为结果未知，除非适配器能够证明这是已知失败。内核**不得**通过重试掩盖这种不确定性。

稳定的因果事实**必须**由类型化字段和封闭枚举表达。不得通过约定 metadata 键定义工具结果、后续处置、错误、Run 的终态失败或控制命令的结算状态。开放 metadata 仍可用于应用和模型提供方扩展，但不能覆盖这些事实。

## 兼容性原则

Kernel API 属于 Compatibility Ring 0，具有最高稳定性门槛。因果语义位于 `core.causal`，参考执行机制位于 `core.interpreter`。跨制品可见的类型并不一定是支持应用直接使用的公共 API。应通过 `scripts/unsupported-public-api-prefixes.txt` 明确审查边界，而不是根据 Java 包名推断。

同一声明可以用精确二进制类型名标识受支持值，用精确 owner 和完整经审查的泛型声明标识内部协作成员。此例外不晋级同级类型、外围类型或所在 package。声明变化或缺失要求重新审查边界；仅有 `@hidden` 不会从公共 API 门禁中移除条目。Public API baseline 仍检查其余受支持接口面。

生产 `AgentMessage` 使用有序 `MessageContent`；`ToolResult` 使用更窄的 `ToolResultPayload`。当前 Java 形态本身不能确立 Public 1.0 freeze。内容变更**必须**保留角色、顺序、身份、Tool 关联、上限及因果闭包，不执行隐藏资源 I/O 或引入 Provider 特有类型。这些要求适用于生产类型、codec、digest 和 provider adapter。

因果契约与权威事实的最终归属不属于常规自动优化的目标。候选方案不能修改因果事实、`UNKNOWN` 处理方式、准入位置、评估依据或晋级规则，再用修改后的规则证明自身正确。经过验证的解释器机制可在独立契约 oracle 下演进。若具体外部模型、崩溃、竞态或协议反例证明某个不变量不完整，契约语义仍可演进；此类变更必须更新契约和对应回归测试。任务得分提升本身不能证明正确性。
