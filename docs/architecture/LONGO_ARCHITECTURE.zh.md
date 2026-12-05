# Longo 架构

> 本文定义 Kernel、Harness、Product 的职责、能力组合与执行边界。发布资格见 [发布标准](../reference/RELEASE_CRITERIA.zh.md)，实际能力组合见 [能力与事实边界](../reference/CAPABILITY_COMPOSITION.zh.md)。

## 0. 定位与职责

Longo 0.1 的 Native Agent 由三层组成，分别承担以下职责：

1. **Product**：选择完整 Native Agent、Profile、trust、应用资源和 Runtime Generation；
2. **Harness**：拥有 Session、Turn、Step、Context、Compaction、Inbox、typed composition 与 immutable Step snapshot；
3. **Causal Kernel**：process-local、provider-neutral 的 causal safety interpreter。

Capability Ecosystem 是连接 Harness 的实现平面；Governance 和 CompileFlow Durable 分别是 authority/policy 与 automatic crash recovery 的正交语义所有者。Typed Extension Fabric 是 concrete contract 的组合法则，Extension Package 是 delivery artifact，`HarnessExtension` 是其中一个 typed face，Profile 是 manifest，composition 是 operation；它们都是真实概念，但不是额外 Runtime 层。

> **Product chooses. Harness composes. Kernel guarantees. Capabilities implement. Governance authorizes. Durable recovers.**

一句话定义：

> **Small kernel. Open seams. Typed extensions. Deterministic composition.** Kernel 只决定“这个模型终态能否成为下一条权威事实、这个 Tool 是否可能已经产生业务副作用”；Harness 通过 concrete typed seams 冻结当前 Step；Product Host 负责 native 组装与应用 Runtime Generation；Capability Module 负责具体协议/后端；Governance 决定 authority；CompileFlow Durable 只决定一个显式 Process occurrence 如何恢复。

技术定位进一步收窄为：**a correctness-first runtime for reliable autonomous agents on the JVM**。
第一方产品定位为：**an evidence-driven software engineering agent with deep JVM intelligence**。Kernel/Harness
分层、Java-native、Session recovery、Sandbox、Permission、Async Tool、Skills、MCP/A2A/ACP、
Tool Search、checkpoint、compensation、Planner 或 Multi-Agent 都是生态基线，不是单点正确性证据。
跨 Runtime 比较应使用相同故障注入、oracle 和证据合同。确定性故障场景见
[Adversarial Reliability Benchmark v1](../reference/ADVERSARIAL_RELIABILITY_BENCHMARK.zh.md)。真实仓库中的
JVM 工程任务和 Coding quality 由 HarnessBench 独立验证。

核心原则是：**Everything above correctness invariants is extensible, but not everything is a Plugin.** Tool 仍是 Tool，Session 仍是 Session，FileSystem 仍是 FileSystem。Extension Package 可以开放，而 `HarnessExtension` 只是 explicit typed capability objects 的 Harness face，不拥有万能 activation context。Skills、MCP、A2A、Sandbox 属于 Harness 的能力域；ACP 属于 Product 与 Coding Agent 之间的互操作 edge。二者实现都必须留在独立 artifact，不能把 SDK、Docker、浏览器或远端协议塞进 `longo-harness`。Built-in 与第三方能力实现必须通过同一个 typed seam；产品协议则只能调用公开 Product/Runtime surface。Governance 和 Durable 可被 Product/Harness 编排，却不因此失去各自的语义所有权。

运行中的 Step 保留精确执行绑定，新的配置和动态能力只影响后续物化。Native 代码变化需要构造新的 Runtime；Durable 恢复必须找到原部署和语义绑定。

### 设计约束

- Kernel 维护因果执行、严格终态、工具结果和不确定性；Session 连续性和上下文由 Harness 持有。
- Tool 描述与可执行绑定分离。READ_ONLY / WRITE 仅表达外部效果边界，不表达确定性、线程安全或可重放性。
- 未结算的工具不自动重放。Local 解释器与 CF Durable 驱动共享已验证的因果语义，但分别承担执行和恢复责任。
- 只有真实能力所需的 typed seam 才进入 Harness；不建设通用 activation graph、service locator 或 middleware。
- Extension 是交付单元，不是领域父接口。能力默认借用，由实际资源 owner 管理其生命周期。
- Built-in 与外部能力通过同一领域契约接入。Step 组合可动态变化，运行时代码以独立 generation 装配。
- 扩展契约的公开资格以实际异构消费者、故障语义与发行验证为准。

## 1. 第一性原理与所有权测试

### 1.1 唯一不可回避的问题

一个 Agent loop 可以删到只剩：

```text
model terminal response
  -> zero or more tool calls
  -> ordered tool results
  -> next model request or final answer
```

但只要 Tool 可能修改外部世界，Runtime 就必须回答：

- terminal response 是否完整、可信、可用于控制；
- ToolCall 是否是该 terminal response 的权威组成；
- 参数是否在 dispatch 前验证；
- Tool 是否可能已经 dispatch；
- 已 dispatch 的 WRITE 失败后，外部结果是已知失败还是未知；
- 每个 ToolCall 是否恰好有一个有序 ToolResult；
- final candidate 是否通过本地契约和最终准入；
- cancel/deadline/budget 与 terminal response 谁在线性化边界获胜。

这些事实无法提升到 Provider、Session、Policy、Product 或 Durable 后再保持同义，所以属于 Kernel。

### 1.2 所有权判定

对任意候选概念依次问：

1. **Universal**：每个正确的 model/tool loop 都需要它吗？
2. **Causal**：它会改变 Kernel 的下一条权威事实吗？
3. **Unliftable**：移到 wrapper 后还能保证 dispatch 前/准入前的精确位置吗？
4. **Stable**：未来五年 Provider、UI、数据库和安全产品变化后，概念仍保持原义吗？

四项都成立才进入公共 Kernel API。跨 artifact 协作类型进入真实语义 owner（例如 `core.causal` / `core.interpreter`），并由显式兼容性台账决定支持级别；项目源码禁止按可见性命名的 generic package。仅某种宿主需要的事实进入所属模块。

具体 Java package 的语义分区、拆包判据以及 Code/Product Host 平包例外的依赖证据见
[Java package 布局](PACKAGE_LAYOUT.zh.md)。

### 1.3 三类可靠性承诺

| 承诺 | Owner | 明确不承诺 |
|---|---|---|
| process-local causal safety | Kernel | 崩溃恢复、会话存储、自动重试 |
| runtime composition + crash-safe conversation facts | Harness | 通用工作流 resume、exactly-once、自动重放 Tool |
| crash-safe Process occurrence | CompileFlow Durable | 会话树、UI history、Agent 产品状态 |

“更可靠”不是把三个状态机叠在一起。它意味着选择一个 canonical execution host，并把其他系统作为显式输入或投影。

## 2. 架构

```mermaid
flowchart TB
  PRODUCT["Product\nNative Agent / Profile / Trust / Runtime Generation"]
  HARNESS["Harness\nSession / typed composition / immutable Step snapshot"]
  KERNEL["Causal Contract + Reference Interpreter\nauthority / occurrence / exact facts / UNKNOWN"]
  CAPS["Capability Plane\nProvider / Skills / MCP / Code / Sandbox"]
  GOV["Governance\nauthority / policy / approval / attestation"]
  DUR["Durable\nProcess occurrence / crash recovery"]
  CF["CompileFlow Process\nAction / Effect / Wait"]

  PRODUCT --> HARNESS
  HARNESS --> KERNEL
  CAPS --> HARNESS
  GOV -. "typed exact admission" .-> HARNESS
  GOV -. "single gates" .-> KERNEL
  DUR -. "alternative host / pure reducer" .-> KERNEL
  DUR --> CF
```

箭头表示“调用/依赖其稳定 contract”；Product 是 composition root。Capability 是实现平面，不是第四层；Governance/Durable 可被 Product/Harness 编排，但不丢失各自语义所有权。Fabric 是设计法则而非可依赖的万能 Runtime；Extension delivery artifact 依赖 Harness typed seams，Harness 不反向依赖 Extension delivery。详细模块图可以继续展示 delivery、adapter 与 Profile，但不得把名词数量解释成 Runtime 层数。

依赖规则：

- `api` 只依赖 JDK；
- `core` 的生产依赖为 `api`、第一方 `protocol`、离线 JSON Schema/Jackson 与 SLF4J API；精确依赖以 [Core POM](../../longo-core/pom.xml) 为准。Protocol 提供严格 JSON 读取与纯值编解码，不拥有连接、请求账本或产品生命周期；
- `harness` 依赖 `api + core`，包含 concrete typed contracts、Session 与 Step materialization；`core` 不依赖 Harness/Extension；
- capability module 依赖 Harness 已由证据冻结的**具体 typed seam**；Harness 不反向依赖 MCP/A2A/Docker/Browser SDK；
- `extension` 依赖 Harness，只把已构造的 typed capability objects 与 Host-resolved artifact evidence 确定性装配进 builder；Harness 不依赖它；
- Governance 装配 Tool/Runner/Gate，不向 `ToolSpec` 写入安全权威；
- Durable 依赖 CompileFlow public API，不让 CompileFlow 反向依赖 Agent；
- Product 是 composition root，解析安装源、trust、配置、provider 选择和 Runtime Generation；Profile 只是其 declarative manifest input；不在 Harness 实现 marketplace/version solver；
- MCP、ACP、Spring AI、OTel 和 Provider SDK 都是独立的协议或集成边界；ACP 连接编辑器/客户端与 Coding Agent 产品。外部协议不替换 Native 主路径。

### 2.1 Agent loop、Harness、Durable 的真实关系

```text
                  Causal Contract evidence
                              ▲
                              │
AgentLoopRunner ─ current reducer/boundaries ─ AgentHarness
                              │
                              └─ Durable certified host/lowering
                                   （CompileFlow 驱动，不调用完整 Agent loop）
```

- Direct 与 Harness execution 当前共享同一个 `AgentLoopRunner`，Harness 通过一个**单一 first-party causal committer**插入必要的存储边界；
- Harness 在进入每个 model/dispatch causal boundary 前解析并冻结 immutable `HarnessStepSnapshot`；Kernel 只消费已解析的 Agent、Tool 和 Context，不发现能力；
- Durable 不运行 `AgentLoopRunner` 再把每一步包成 Effect，也不从 Session 推断恢复位置；它可以复用当前 pure state semantics，但 CompileFlow 驱动的 topology 是另一种必须独立认证的 interpreter mechanism；
- Durable 将不可变 Agent Plan lowering 为 Process definition，CompileFlow 是唯一 program counter；
- Product 可以把 Durable 完成结果投影到 Session，但该投影不参与 Durable recovery。

### 2.2 运行时与部署身份

Host 负责 Runtime Generation 和部署身份。HarnessRuntimeIdentity 与 Step digest
分别描述能力组合和当前执行事实，不等同于整个产品的制品身份。
Durable Run 恢复时还必须核对原始部署制品及语义绑定。

配置和 Skill 属于有界数据；Native 能力由 Host 显式装配；外部执行由独立进程或协议承担。
具体约束见 [Harness 契约](HARNESS_CONTRACT.md)。

## 3. Kernel Contract

### 3.1 Contract 与 Reference Interpreter

`longo-core` 物理模块保持不变，但语义上明确分为：

- **Causal Contract**：规定所有 supported interpreter 永远必须保持的
  authority、occurrence identity、no-orphan、exact binding、UNKNOWN、bounds 与
  linearization；
- **Reference Interpreter**：`AgentLoopRunner` 当前采用的 sequential loop、
  complete Tool batch、steer/follow-up 消费时机、state phase、executor 和
  validation algorithm。

0.1 提供一个 production interpreter。它在一次 process-local Run 内，将模型的终态转换为一组完整有序的 Tool observations，或一个通过最终准入的 final answer。其他 interpreter 也须满足下列因果约束，见 [Kernel 契约](KERNEL_CONTRACT.md)。

### 3.2 所有 supported interpreter 必须保持

1. provisional observation 与 authoritative terminal Model fact 分离；
2. closed、fail-closed model terminal status；
3. stable message / external-operation occurrence identity；
4. issued/pending/settled/unknown fact 不丢失、不 orphan；
5. advertised contract 与 executed binding 在权威 lifetime 内保持一致；
6. authoritative dispatch/admission 前完成 contract validation；
7. 可能改变 externally meaningful state 的操作与非主动修改操作相区分；
8. possible-dispatch 的线性化事实、保守 UNKNOWN 与 no hidden replay；
9. hard bounds、deadline、cancellation、control acceptance、settlement 与 final authority 的线性化；
10. one exact pre-dispatch Tool admission gate and one final admission gate；
11. 一个 Run 只产生一个 authoritative final result；
12. 有界、被动、不能改变执行 truth 的 observation。

当前 `READ_ONLY / WRITE`、JSON Schema、ordered complete Tool batch、
`AgentLoopState.Phase` 与 deterministic reducer 是 0.1 reference mechanism，
不是永远只能使用这些 Java shape/算法的宪法条款。当前同步 Tool API 仍严格保持
一一关联和原序闭合；未来 async interpreter 必须新增并证明显式 occurrence
lifecycle，不能静默重解释现有 transcript。

### 3.3 Kernel 永远不拥有

- Session、conversation tree、branch、fork；
- long-term memory、retrieval、compaction；
- Context source 的发现与生命周期；
- Role/tenant/ACL/risk/approval/audit/attestation；
- Durable retry、reconcile、compensation、lease、worker；
- Provider routing/fallback、credential、rate limit；
- sandbox、workspace、terminal、patch；
- Skills、MCP、A2A、multi-agent、subagent；
- OTel exporter 或某一版 semantic convention；
- 通用 plugin/DI/hook/middleware OS；
- background scheduling、队列、HTTP/UI 产品语义。

### 3.4 禁止的扩展形态

- `Manager/Coordinator/PluginContext` 式万能接口；
- 可改变控制流的 observer；
- 多个 before/after middleware 链共同拥有 Tool dispatch；
- `Map<String,Object>` 中具有隐式控制语义的魔法键；
- 为未来可能性提前冻结 Provider SDK、Durable 或产品对象；
- 用 Session checkpoint 声称通用 exactly-once。

## 4. Model boundary：终态及失败分类

### 4.1 目标协议

`ModelResponse` 必须包含 Provider-neutral 的 closed status：

```java
public enum ModelResponseStatus {
    COMPLETE,    // 只有它允许 Tool dispatch 或 final admission
    INCOMPLETE,  // output/token/context limit 等，任何 ToolCall 都不得执行
    REJECTED,    // safety/refusal/malformed protocol 等已知非成功终态
    UNKNOWN      // adapter 不认识或无法证明的终态，fail closed
}
```

raw provider reason 只作为有界 evidence 保存，绝不直接驱动 Kernel。

参考映射：

| Provider 事实 | Kernel status |
|---|---|
| normal stop / tool calls complete | `COMPLETE` |
| max tokens / output limit | `INCOMPLETE` |
| safety/content filter/malformed call | `REJECTED` |
| missing/new/ambiguous reason | `UNKNOWN` |

不变量：

```text
status != COMPLETE
  => no tool dispatch
  => no final admission
  => no heuristic fallback from raw string
```

这修复当前实现只识别 `length/max_tokens/max_output_tokens` 的 fail-open：任何新 reason 都不能被误当作完整 final，也不能带着截断参数执行 Tool。

### 4.2 Model call failure

`ModelFailureKind.RETRYABLE` 必须删除。Retry 是宿主策略，不是外部调用结果。

```java
public enum ModelFailureKind {
    KNOWN_FAILURE,
    UNKNOWN
}
```

- adapter 能证明请求未形成成功响应时报告 `KNOWN_FAILURE`；
- Provider 接收、计费、响应或 hosted effect 无法证明时报告 `UNKNOWN`；
- model boundary 一旦 `possiblyStarted`，任何未分类异常都必须保守降为 `MODEL_OUTCOME_UNKNOWN`；
- timeout/cancel 在 dispatch 可能开始后同样是 `MODEL_OUTCOME_UNKNOWN`；
- Kernel 不自动重试 Model。

Provider 是否建议重试、`retry-after` 和 error category 可以进入 adapter evidence，但不能直接控制 loop。

## 5. Tool / Effect

### 5.1 Tool、治理与恢复的边界

Tool 描述可调用操作及其输入输出，治理层负责调用权限，Durable 宿主负责持久恢复。
Local 执行不承担未启用的恢复策略。

### 5.2 `ToolSpec` 只描述 model-facing declaration

目标字段：

```text
name
description
input JSON schema + dialect
optional output JSON schema
```

以下字段不属于 `ToolSpec`：effect、risk、approval、capability、recovery、compensation、concurrency、timeout。

### 5.3 executable `Tool`

```java
public final class Tool {
    ToolSpec spec();
    EffectKind effectKind();
    Duration timeout();
    ToolHandler handler();
}

public enum EffectKind {
    READ_ONLY,
    WRITE
}
```

语义边界：

- `WRITE`：调用可能改变应用可观察的业务状态；dispatch 后无法证明结果时必须 `UNKNOWN + STOP`；
- `READ_ONLY`：声明不改变应用业务状态；它**不**声明纯函数、确定性、幂等、无计费、线程安全或可自动重放；
- effect 描述的是最终 composed handler 的业务语义；Governance decorator 自己的审批/audit 失败必须显式分类，不能把未知写成已知拒绝；
- Kernel 不基于 `READ_ONLY` 自动 retry，也不据此推断并行安全；
- 并行调度是后续 runtime policy，0.1 默认串行。

### 5.4 Tool result

执行结果与循环推进保持正交；当前 `ToolResult` 还独立保留本地结果准入 `ResultAdmission`，不能把结果校验拒绝改写成外部操作未成功：

```text
Outcome:     SUCCEEDED | KNOWN_FAILURE | UNKNOWN
Disposition: CONTINUE  | STOP
```

强不变量：

- `UNKNOWN` 必须 `STOP`；
- WRITE 在 possible dispatch 后的 timeout、cancel、未分类异常必须 `UNKNOWN`；
- schema/unknown-tool/policy-deny 等 dispatch 前事实是 `KNOWN_FAILURE`；
- 成功 output 在进入 transcript 前必须通过 output schema；
- Local 不重放同一 invocation。

## 6. Public API

### 6.1 静态定义与单次 Run 分离

`Agent` 保存 identity、version、instructions、model、tools、output contract 与 provider-neutral options。
`Agent.metadata` 只保留有界 application annotations：不授予 authority，也不进入 canonical Agent contract
digest。Tool declaration 只保留所有 Provider adapter 都真实投影的 name、description 与 schema；
Provider 专属能力必须以后以 typed option/capability 增长，不能用开放 metadata 假装支持；
workspace root identity 属于 Product/application execution binding，不进入 Agent annotations。

`RunLimits` 每次调用传入：

```java
runner.start(agent, request, limits)
```

它包含 turns、tool calls、时间、输入/输出字符、token/cost evidence 和 event 等硬上限。宿主可以施加更小上限；Agent 不携带用户本次 Run 的预算。

`AgentRequest` 只含 USER messages 与 request metadata。`SessionId` 属于 Harness 调用，不属于 Kernel request。

### 6.2 可演进 ABI

以下 growth-heavy aggregate 在 0.1 freeze 前必须从 public record 转为 final class + builder/factory：

- `AgentMessage`；
- `ModelCapabilities`；
- `ToolSpec`；
- `RunLimits`。

真正封闭、值语义稳定的小对象可以继续 record：`AgentId`、`RunId`、`TurnId`、`MessageId`、`ToolCallId`、`ModelUsage`、cursor/head 等。不做机械的 record-to-class 改写。`ToolResult` 当前为 final class；执行结果、结果准入、循环推进与 `ToolResultPayload` 分别保留自己的事实。

当前 `AgentMessage` 使用 ordered `MessageContent`，Tool 结果使用较窄的 `ToolResultPayload`；生产类型存在不等于 Public 1.0 已冻结。内容变更仍须在实际消息校验、Step digest、Session/Durable codec 和异构 Provider adapter 上证明顺序、authority、资源身份、上限与无损投影；不回到平行 proof-only 模型，也不引入万能 `ContentPart`。

### 6.3 稳定终止分类

Kernel `RunTermination` 只保留稳定因果类：

```text
COMPLETED
CANCELLED
LIMIT_REACHED
LIMIT_UNVERIFIABLE
MODEL_FAILURE
MODEL_OUTCOME_UNKNOWN
TOOL_FAILURE
TOOL_OUTCOME_UNKNOWN
REJECTED
HOST_FAILURE
INTERNAL_FAILURE
```

Session、Context、Governance 等细节由所属模块的 `reasonCode` 表达；Kernel enum 不认识 optional layer。

### 6.4 Events

保留一个有界 event envelope；每个领域拥有自己的 code vocabulary。Kernel 不再通过一个中央 `AgentEventCodes` 类声明 Session、Approval、Attestation、Product code。

Observer 永远被动：失败被隔离，不能改变 reducer、dispatch 或 terminal result。

## 7. Kernel 内部实现

### 7.1 一个物理模块、两类内部责任

`longo-core` 不再用“共享两个构件”暗示某个 class topology 就是
Constitution。当前内部实现包含：

1. **Contract-supporting semantics/mechanisms**：identity、transcript
   integrity、contract/final validation、possible-start evidence、UNKNOWN、
   exact Step binding、hard-bound/control/final linearization；
2. **Reference interpreter mechanisms**：`AgentLoopRunner`、
   `AgentLoopState.Phase`、sequential Tool batching、steer/follow-up queue policy、
   boundary waiting、semaphore/executor 与 event delivery。

它们分别位于 `core.causal` 与 `core.interpreter`，并通过显式台账排除在支持的 public API baseline 之外。某个 helper
支撑因果契约 不意味着它本身是不可替换 API；未来 certified interpreter
必须服从同一不变量，但不必复用当前 reducer、phase graph 或 executor。

不引入完整 Command/Effect algebra。Java 调试、堆栈和调用路径保持直接。

不引入 `AgentLoopPlugin`、`CausalInterpreterSPI` 或第二 Maven module。候选
parallel/async/speculative interpreter 只有在独立 property/differential、
fault/race/crash 与 held-out Product evidence 通过后才可能产品化；当前不实现。

### 7.2 单一 causal committer

Harness 不能包装已经完整执行 Tool 的 `AgentLoopRunner`。当前 reference
interpreter 因此接受一个单一 first-party `CausalCommitter`，位置固定、不可链式扩展：

```text
commitToolIntent(assistant ToolCall message)
commitToolResult(ordered ToolResult message)
commitFinal(final assistant message)
commitContinuation(provisional candidate + runtime-owned feedback)
```

Direct execution 使用 no-op committer；Harness 使用 Session committer。它不是通用 hook，也不向用户开放。

当前 reference interpreter 的固定顺序：

```text
model terminal
-> validate closed status
-> validate complete response shape
-> preflight complete Tool batch
-> evaluate the single ToolAdmissionGate for every exact call
-> commit assistant ToolCall intent
-> dispatch call i
-> classify + validate result i
-> commit result i
-> next call
-> next model turn
```

Final 路径：

```text
complete model terminal without calls
-> output schema
-> local state transition validation
-> single FinalizationGate
   -> ACCEPT: commit final -> COMPLETED
   -> CONTINUE: atomically commit candidate + feedback -> next Step
   -> REJECT: REJECTED without accepted final commit
```

`FinalizationGate` 决定 candidate 能否成为正式 final result，以及按 ACCEPT/CONTINUE/REJECT 规则进入权威 transcript。Provider text delta 是临时展示事实，可以在 gate 决定前出现；REJECT 不得把该 candidate 当作已接受 final，也不得将它作为 accepted final 提交。需要“审核通过前不可见”的业务必须在 Host 的展示/发布边界隐藏临时观察，不能仅凭配置 final gate 推断已经获得输出保密或发布审批能力。当前契约由 `AgentLoopRunnerConformanceTest.finalAdmissionBlocksTheCandidateFromTheFinalResult` 固定。

### 7.3 两个固定 Kernel decision boundary

Kernel 只允许两个单一、非链式、不可 rewrite 的 Host gate：

```text
ToolAdmissionGate
  exact binding + JSON/schema + complete-batch limits 后
  assistant intent commit 与任何 handler dispatch 前

FinalizationGate
  final candidate/schema/state-transition validation 后
  ACCEPT/CONTINUE/REJECT 与任何 accepted final commit 前
```

Policy/Approval 不能完全包在 WRITE handler 内：审批等待若跨越外层 Tool deadline，Kernel 无法证明 business handler 未开始，会把“尚未执行的审批失败”误判为 `TOOL_OUTCOME_UNKNOWN`。因此 Tool gate 是一个经 fault evidence 证明不可上提的 causal seam。它只暴露 exact Kernel facts，不包含 Policy/Approval/Risk/Guardrail vocabulary；异常、null、timeout 统一 fail closed 为 `HOST_FAILURE`。

## 8. Harness：Typed Extension Fabric + immutable Step composition

Harness 的第一性原理定义是：

> **把最小 Agent Kernel 装配成一个真实可工作的 Agent Runtime 的运行时编排层。**

它不是“更大的 Kernel”，也不只是 Session wrapper。它通过 concrete typed seams 组合能力，但不是 Plugin container：

```text
Product Host / explicit profile
  built-in + resolved Harness Extension faces + protocol adapters
                    ↓
Typed Harness
  Session / ToolProvider / ContextContributor / ToolExposurePolicy
                    ↓
Immutable StepComposition
                    ↓
Kernel
```

Harness 只知道具体 contract 的领域组合规则，不知道能力来自 built-in、Maven、Spring、Skill、MCP 或 A2A。ACP 产品 edge 消费公开 Native Agent/Product surface，不伪装成 Harness capability source。`HarnessExtension` 只是 Package 的 typed Harness face。**Extension ≠ Capability ≠ Consumer。**

### 8.1 Harness 负责

- concrete typed capability contracts、domain-specific composition rules、scope 与 step visibility；
- PROVIDE、SELECT、PROJECT、DECIDE、OBSERVE 各自使用明确 authority 和组合代数；
- 在每次 Provider request 前生成 immutable `HarnessStepSnapshot`，保留 exact schema/handler binding 至 Tool batch settle；
- Host-assigned `HarnessRuntimeIdentity` 与动态 Step digest 的两级身份；
- `ContextContributor`、ordered `ContextProjector`、`ToolProvider` 与 Developer Preview `ToolExposurePolicy` 组合；
- Resource、Prompt 和 Agent delegation 的接口在独立适配器验证后确定；
- run inbox、steering/queued follow-up 和 capability refresh 的边界；
- `SessionId`、snapshot head/cursor/page、CAS append；
- canonical conversation facts；
- request USER messages 的先持久化；
- assistant ToolCall intent-before-effect；
- ordered ToolResult/final settlement；
- interrupted tail repair；
- bounded history projection；
- ephemeral context source/materialization；
- single-writer 冲突和 session commit unknown；
- 把已解析、已绑定的 exact Tool 和 CONTEXT 交给 Kernel；ToolCall/ToolResult 结构闭合仍由 Kernel 拥有。

### 8.2 Harness 不负责

- MCP/A2A wire protocol、OAuth、stdio process、Docker/K8s/browser/LSP 的具体实现；
- 在尚无两个独立 consumer 时冻结万能 `ExecutionEnvironment` / `Sandbox` API；
- 把所有领域概念变成 Plugin、generic base interface 或 `Capability.execute(Object)`；
- 字符串/Object service locator、万能 `PluginContext`、generic event bus 或 waterfall middleware；
- activation graph、generic dependency injection、reversible registration scope、graph lease 或 in-JVM unload；
- arbitrary classpath scanning、package 下载、marketplace、semver solver、hot JAR 或通用 bundle patch language；
- 把 ClassLoader/JPMS/Node VM 描述成安全 sandbox；
- 在 model request 或 Tool dispatch 途中静默刷新 capability；
- policy 的 ALLOW/DENY 语义或 Durable recovery policy；
- 自动 resume 一个崩溃中的 Run；
- 自动重放 unresolved Model 或 Tool；
- exactly-once 外部副作用；
- Durable retry/reconcile/compensation；
- 多 writer merge、分布式 lease；
- auth、tenant、approval 的权威语义，以及 UI、branch 产品语义。

### 8.3 Harness Core 与 Harness Capabilities

```text
Product / resolved AgentProfile
             │
             ▼
 Extension Package/Harness Face ─► typed capability objects
             │                       built-in / skills / mcp / a2a
             ▼
       Typed Harness Services
             │
             ▼
            Kernel
```

`longo-harness` 只含：

- Session、Context assembly、Compaction、Inbox；
- 已证明的 typed service/contribution contracts；
- domain-specific composition validation、Runtime identity 与 Step digest；
- immutable step snapshot 与组合到 Kernel `Agent`/`Tool`/model context 的 adapter。

`longo-extension` 单向依赖 Harness，只含 immutable descriptor、typed objects、Host-resolved artifact evidence 与 deterministic startup assembly。Harness 不反向依赖该模块。

独立 artifact 才含：

```text
longo-skills
longo-web-search
longo-mcp
longo-acp
longo-a2a
longo-sandbox
longo-code
longo-browser
...
```

`longo-acp` 同样保持独立 artifact，但它调用 Product/Runtime surface，不进入上述
Harness capability materialization path。

禁止 `longo-harness -> MCP SDK + A2A SDK + Docker + K8s + Browser`。正确依赖是 `longo-mcp -> longo-harness -> longo-core -> longo-api`。

### 8.4 Typed Step Fabric 的五种语义动词

```text
Typed Step seam
       │
       ├── PROVIDE：贡献 owned、bounded facts、options 或 exact bindings
       ├── SELECT：从 Host-approved immutable universe 中选择一个 exact binding
       ├── PROJECT：按明确不变量派生 consumer-visible view
       ├── DECIDE：在一个命名 causal boundary 执行 authority
       └── OBSERVE：只读 committed immutable facts
```

这是架构 taxonomy，不要求存在六个 generic interface 或 Plugin 父接口。稳定 API 始终是 `ToolProvider`、`ContextContributor`、`ToolExposurePolicy`、`SessionStore`、`ToolAdmissionGate` 等具体领域 contract。普通业务代码持有显式 Java 类型，禁止 `Object get(String)`、`Map<Class<?>, Object>` 和通过类型擦除猜 cast。真实 typed decorator 仍可在领域内出现，但不能反推出万能 middleware/wrapper role。

Built-in 与外部实现必须走同一 seam。例如 Native tools、MCP tools 和 Jira Extension tools 都实现 `ToolProvider`；Harness 不按来源分支。Scope 同样属于 concrete contract：Runtime、Session、Step、Invocation 在各自领域 materialize，不由 Extension 随意访问 global mutable context。

### 8.5 Extension Package / Harness face delivery 与两级 Generation

```text
resolve Product/Profile plan
  -> Host resolves exact artifact bytes/source/digest
  -> construct application-owned typed capability objects
  -> validate all longo-extension/provider identities and bounds
  -> deterministic explicit startup assembly
  -> create Runtime Generation identity
  -> each Step materializes dynamic values into a new immutable snapshot
```

0.1 `HarnessExtension` 只是 Extension Package 的 immutable Harness face：descriptor 与一组 explicit typed objects；没有 `ContributionType<T>`、`install(context)`、activation callback、dependency lookup、registry、event bus、reload、unload 或 sandbox。Product Host 构造并拥有 client/resource。`ExtensionPackageManifest` 只表达 package identity、API compatibility 与 named entrypoints；entrypoint declaration 不等于 discovery、activation、permission 或 authority。`ResolvedExtensionArtifact` 的 digest 与 source 由 Host 计算，Extension 不能自证 provenance/trust。完整输入必须在修改 Harness builder 前验证，避免 partial composition。

Package/Product 层未来可以在真实多插件协作证据出现后增加 declared dependency + exported typed API，必要时增加 Product-owned typed extension point；这类 point 永远不能成为新的 Harness authority registry。原则是：**Generic composition belongs where packages meet; explicit typing belongs where authority begins.**

身份严格分两级：

- **Runtime Generation**：Host 创建的一次 JVM/deployment 与按领域 canonical ordering 冻结的 native provider/policy/artifact identity；Java bytecode 或 dependency 变化必须创建新 generation/process；
- **Step Composition Snapshot**：Context、Skill/MCP/A2A discovery、exact Tool schema/handler、policy 与可见问题；动态变化只进入下一 Step。ACP 协议 Session/控制状态不属于 Step composition。

原则是：**Hot composition, not hot bytecode.** Standalone 产品未来可 launch/admit/route/drain/terminate 新旧 generation；Embedded Spring 使用正常 redeploy。ClassLoader、JPMS、PF4J 不进入 public semantic API，也不被描述为 security boundary。

### 8.6 能力接口与 Step 快照

Harness 通过以下接口组合上下文、工具和可见性策略。

```java
interface ContextContributor {
    CompletionStage<List<ContextItem>> contribute(HarnessStepContext context);
}

interface ToolProvider {
    CompletionStage<List<Tool>> tools(HarnessStepContext context);
}

interface ToolExposurePolicy {
    CompletionStage<Set<String>> exposedToolNames(
        List<ToolSpec> tools, HarnessStepContext context);
}
```

`ContextProjector` 是 ordered high-authority PROJECT seam：当前 Product 的 Tool-loop guard、Provider continuation compatibility 与 Context compaction 是三个独立 projector。它可以裁剪普通 Context，但不能增加、删除或替换首个 canonical SYSTEM，也不能在其他位置产生 SYSTEM；Harness 在每次投影后以及最终 freeze 前重新验证 transcript。可选 Provider 的 `StepProblem` 会进入 digest 和 Durable evidence，因此只保留稳定 code、Provider identity 与不含原始异常 message 的有界类型摘要。`ToolExposurePolicy` 是 Developer Preview 的单调 PROJECT seam；它已经进入显式 `HarnessExtension.Builder`，但不会由 generic contribution registry 自动授予任何 Extension。

`HarnessStepContext` 只包含 session/run/step identity、request metadata、deadline/cancellation 等有界事实，不是 service locator。Capability provider 自己持有协议 client/backend；Harness builder 注册默认是借用，关闭 Harness 不隐式关闭 host-shared client。

每个 Provider request 前：

```text
bounded closed session history
+ current user request
+ ContextContributors
+ Harness-owned Agent ToolProvider（投影 Agent static tools）
+ external/bundled ToolProviders
    -> validate bounds / duplicate names / schemas
    -> every exposure policy sees the same complete ToolSpec universe
    -> intersect KEEP/HIDE results; preserve original order/exact bindings
    -> bind Host Runtime Generation identity
    -> immutable HarnessStepSnapshot + retained exact Tool objects
    -> exact ModelRequest
```

不变量：

- snapshot 记录 Runtime Generation、provider identity/revision/artifact、Tool READ_ONLY/WRITE、timeout 与动态 value digest，但不默认将动态 payload 持久化；
- Provider 看到的 schema 与这一 Tool batch 使用的 exact `Tool` object 相同；
- live Skill/MCP/A2A refresh 只影响下一 Step；native handler 只随新 Runtime Generation/进程替换；
- duplicate model-visible name、超限或 required provider 失败在 Model dispatch 前 fail closed；
- optional contribution 只能通过 Host registration 的显式 `optional*` verb 降级，不得产生半张快照；
- Context 使用 `CONTEXT` authority，不得因 Skill/Resource/Repository 文本被升为 `SYSTEM`。
- exposure policy 不能 add/rename/rewrite/reorder/wrap/execute Tool；失败、null 或 universe 外 name 必须 fail closed；
- hidden Tool 同时从 ModelRequest 与 Step executable binding 删除；未来 tool search 只能在 Step N warm selection，使 exact Tool 在 Step N+1 正常出现，不能用 `tool_call(name)` 建隐藏 dispatch 旁路。

### 8.7 Authority 与组合语义

不提供 `on(String, Object)` 或通用 waterfall。领域 owner 必须选择并冻结明确 contract：

- PROVIDE 只能贡献它拥有的 facts/options/bindings；
- SELECT 只能从 Host-approved immutable universe 选择一个 exact binding，禁止 last-one-wins；
- PROJECT 每一步都必须重验 owner invariants，单调 projection 只能缩小 view；
- DECIDE 必须定义 fail-closed aggregation；
- OBSERVE 只能观察 committed facts；
- Kernel causal gate 保持单一非链式 Host boundary，不能变成 extension middleware。

这是 authority taxonomy，不是全局万能总线。ContextProjector 等已有 transform 必须是具体、authority-preserving、确定顺序的领域 contract；它不创设 generic Transformer primitive。Governance 继续在内部聚合 policy，再向 Kernel 提供一个 exact typed gate。

### 8.8 Trust 与执行位置

| 类别 | 运行位置 | 规则 |
|---|---|---|
| Trusted native artifact | JVM in-process / startup | 与进程同权限；由 Host 显式依赖和组装 |
| External capability | process / MCP / A2A / protocol | trusted adapter 投影 typed services；远端拿不到 JVM runtime context |
| Product protocol peer | ACP / first-party App Server | 只调用公开 Product/Runtime surface；协议 Session 不成为 Kernel/Harness Session |
| Agent-generated code | isolated process/runtime | inspect/generate/test/replace generation；默认不得进入共享 JVM |

Capability contract、artifact source、Host-computed provenance、trust decision 和 execution location 是独立事实。ClassLoader/JPMS 只可作为装载/命名空间机制，不是 security boundary。

### 8.9 AgentProfile

`AgentProfile` 是 Product-owned composition manifest，不是 Kernel/domain model：它选择 native artifact、protocol source、配置引用与 provider，不携带 executable code。0.1 由 Host 消费 resolved plan；至少两个 Product 组合和真实升级案例出现前，不冻结 bundle/patch language、dependency solver 或 dynamic loader。

### 8.10 Resource、Prompt 与 Agent delegation 的接口条件

Resource、Prompt 和 Agent delegation 归属 Harness。公开 Java 接口需由不同适配器验证相同的行为。

- Resource：local/Skill bundled + MCP，证明 discover/read/lazy/bounded，不自动注入 Context；
- Prompt：local template + MCP prompt，证明 explicit activation/render，不静默升为 SYSTEM；
- Agent delegation 不属于当前公开能力，不在本版本声明其协议实现。

MCP 适配器按 `2026-07-28` 协议验证 stateless request metadata、`server/discover`/version negotiation、Tools/Resources/Prompts
三种 authority、deterministic/cacheable listing、`subscriptions/listen` 与 MRTR `input_required`。Roots、
Sampling、Logging 已在该 revision 弃用，新实现不得据此冻结 Harness seam；兼容旧服务器只能留在
versioned adapter。MCP Tasks 是独立协议 extension，也不与 A2A Task 或 CompileFlow Durable 合并成
一个通用 Task abstraction。

当前 opt-in、非发布的 `longo-mcp-conformance` 已用 Java 17 直接驱动 pinned 官方
TypeScript SDK v2 stdio peer，证明 envelope/discover、三类 primitive、cache、MRTR state integrity 与
subscription-scoped change 的线上消息格式。Resource/Prompt 接口还需 local/Skill + MCP 异构 projection、bounded catalog、next-Step snapshot 与
interaction/possible-dispatch matrix 通过后才能冻结。

Execution substrate 只冻结 owner，不冻结接口。Code 的 Host/OCI command mechanisms 继续由关闭式 `CommandRunner` facade 拥有；只有 MCP stdio、Terminal 或 Browser 等第二个独立 consumer 证明共同 filesystem/process/workspace 不变量后，才允许提炼 Harness seam。

### 8.11 Canonical Session 不是 Model Context

Canonical Session 是完整 append-only conversation；Model Context 是每次 Run 的有界投影：

```text
fresh SYSTEM from current Agent definition
+ bounded closed conversation tail
+ current USER request
+ ephemeral CONTEXT
```

约束：

- Session 永不因为 `maxInputMessages` 较小而拒绝打开；
- `maxInputMessages` 只约束投影后的单次 model request；
- 默认 materializer 读取 snapshot 的有界 suffix，不扫描 100k 全量 history；
- tail cut 不得留下 orphan ToolResult，或丢失 ToolCall 但保留其 result；
- unresolved tail 必须先修复再投影；
- dynamic context 默认不写 canonical conversation；需要审计的宿主记录 provenance/digest 或单独快照；
- repository instruction 等不可信内容使用 `CONTEXT`，不升级为 `SYSTEM`。

0.1 默认不调用 LLM 自动摘要。Compaction 是 Harness 的可选 materializer/provider，不是 Kernel contract。

### 8.12 crash-safe transcript 算法

正常路径：

1. CAS append USER request；
2. 调用 model；
3. 完整验证 status、ToolCall identity/schema 和 batch bounds；
4. 在任何 handler 前 CAS append assistant ToolCall message；
5. 默认按 provider 顺序执行 Tool；
6. 每个结果产生后立即 CAS append对应 ToolResult；
7. 只有已经成功 settle 的前缀可以影响下一步；
8. 所有结果闭合后才发下一次 model request；
9. final gate 通过后 CAS append final message。

reopen 规则：

- assistant ToolCall 无 matching result：按原序 append synthetic `TOOL_OUTCOME_UNKNOWN` results；
- synthetic 文本明确“可能已经执行，不得盲目重试”；
- 修复后 append/返回 interrupted terminal fact并停止；
- Harness 不在 reopen 中调用 model；
- 用户显式提交“继续/检查状态”是新 request、新 Run、新模型决定；
- append 响应丢失时返回 `SESSION_OUTCOME_UNKNOWN`/host failure；调用方按 exact message ID + snapshot 检查，Harness 不盲重试 append。

对 whole-batch intent 来说，崩溃可能把尚未真正 dispatch 的后续调用也标为 UNKNOWN；这是最小设计的保守性。若真实产品证明需要更精确的 `NOT_STARTED`，可以在 Harness 增加内部 per-call start fact，但不能通过猜测把未知降级为未执行。

### 8.13 存储契约

最小 `SessionStore` 必须支持：

- stable `head(sessionId)`；
- snapshot-bound paged/suffix read；
- `append(sessionId, expectedVersion, entries)` CAS；
- 返回 exact new head；
- 已知未提交拒绝与可能已提交异常可区分；
- 单次 append 原子；
- entry sequence 连续且 message/call identity fail closed。

本地文件 adapter 在支持目录 channel 的文件系统上执行 file `force`、atomic move、directory `force`，
directory `force` 失败按“可能已提交”返回，禁止盲重试。JDK 默认 Windows provider 不暴露等价目录同步
primitive，因此只能承诺原子可见性，不能把它表述为断电级目录持久性；需要该级别承诺时选择已证明的
文件系统或 PostgreSQL/Durable backend。

文件和 PostgreSQL backend 属于 Harness provider 模块。Kernel API 不依赖数据库。

### 8.14 Provider edge：三层支持，一个语义 Owner

CompileFlow 只冻结极薄的 `AgentModel` request/response/stream boundary，不建设 Universal Provider
Runtime。Provider 支持分为：

1. Tier A Native Fidelity：只有 correctness/product fidelity 证据成立时，使用官方 SDK 直连；首个实现是
   OpenAI Responses，保留 opaque continuation、stable ToolCall identity、indexed stream 与 explicit usage；
2. Tier B Ecosystem Coverage：Spring AI `ChatModel` 是可选长尾/Java 生态 bridge；不使用 `ChatClient`、
   Advisor、ToolCallingAdvisor、Memory 或 Spring-owned Tool loop；
3. Tier C Bring Your Own：应用直接实现 `AgentModel`，不依赖上述任一框架。

官方 SDK 和 Spring AI 都只拥有 transport/mapping mechanics。Spring AI adapter 自身不重试；要声明 exact
single-dispatch causality，注入的 `ChatModel` 及底层 provider client 也必须显式关闭 retry。Tool execution、
Session、Context、Governance、Durable、terminal authority 与 post-dispatch `UNKNOWN` 永远由 CompileFlow
拥有。删除 Spring AI 只能减少 Provider coverage，不能改变 Runtime semantics。Dynamic Tool Search 属于
Harness `ToolProvider` 在 Step materialization 前的 bounded retrieval，不能借 Advisor 建立第二 registry。

## 9. Governance：围绕 exact invocation

### 9.1 Owner

Governance 拥有：

- exact Tool invocation + run/turn/call/request context policy；
- approval、grant、expiry、actor、tenant；
- admission manifest 对允许执行的 Agent contract 做部署准入；
- 基于 canonical Agent contract 与 `HarnessStepSnapshot.digest()` 的 Step attestation/audit；
- security-specific finalization；
- 失败与未知的持久证据。

它不把 risk、capability、approval policy 写回 Provider-facing `ToolSpec`。

### 9.2 组合方式

- Product 输入准入：如真实产品需要，在调用 Kernel 前由 Host 的显式 typed gate 完成；不存在未执行的通用 InputGuardrail API；
- Tool policy/approval：Governance 将所有 exact-call authority 组合成一个 `ToolAdmissionGate`；Kernel 在 schema/limits 后、intent/dispatch 前调用一次，禁止 middleware chain；
- Output policy/verifier：组合成一个 `FinalizationGate`；
- passive audit：订阅 domain events 或持久化 Step attestation，但不能复制 Step truth 或改变控制；
- durable approval：在 Durable lowering 中映射为 CompileFlow Wait/Trigger，而不是 Local future 伪装成 durable state。

Kernel 只看 composed Tool 与一个 named finalization gate，不建设 middleware registry。

## 10. Durable：Process 原生执行

### 10.1 当前权威事实

CompileFlow Durable 已接受并实现以下模型：

- Effect 仍然是 Process Definition 中的 Action execution semantics；
- `ActionExecution.REPLAYABLE | EFFECT` 属于定义中的 Action；
- `EffectPolicy` 拥有 `manual | retry | reconcile`、attempt、delay、recovery deadline 和 reconcile Action；
- Process 可以在 occurrence issue 前从确定性状态解析 closed `EffectRecoveryPlan`，Kernel 将解析结果随该 occurrence 一次性冻结；
- Runtime 从 exact Process definition 解析 Action，不存在第二套 `ProcessEffectBinding` registry；
- Agent Durable 使用一个 bundled TBBPM `ProcessDefinition.Classpath`；Start 解析后由 CompileFlow 以 definition digest 注册 exact Local Process，BPMN/TBBPM frontend 差异不进入 Agent runtime protocol。

因此旧 Agent Durable 代码引用的 `ProcessEffectRef`、`ProcessEffectDefinition`、`ProcessEffectBinding`、`PureActionBinding` 已被删除，不再是可冻结边界。

### 10.2 正确 lowering

Durable module 只使用一个 immutable bundled `durable-agent` Local Process definition。每次 Start 以 explicit
classpath definition 原子解析、内容寻址注册并创建 Run，输入是
`DurableAgentDeployment`（Agent、borrowed Harness、有限 Model/Tool/policy universe 与 Host provenance）
和 `AgentRequest`；Run 只持久化 semantic binding digest 与 serializer-safe frame，不为每个 Agent、
Tool 集合或请求生成新的 Process definition：

```text
deterministic prepare/admit/reduce/finalize steps
    -> Action execution="replayable"

Harness Step materialization
model request
generic external Tool call（包括外部 read）
external FinalizationGate decision
    -> Action execution="effect"
       + occurrence-frozen EffectRecoveryPlan
```

关键约束：

- `EffectKind.READ_ONLY` **不能自动映射** `ActionExecution.REPLAYABLE`；外部读可能非确定、计费、限流或随时间变化；
- Provider 默认 `EFFECT + manual`，只有 exact `DurableModelBinding` 显式提供经过证据的 reconcile/retry policy 才自动恢复；
- Tool 默认 `EFFECT + manual`；`DurableToolBinding` 才能声明 retry/reconcile；
- 纯本地、确定、无外部依赖的 action 只有在 lowering 显式证明时才使用 `REPLAYABLE`；
- recovery policy 不回流到 base `Agent`/`Tool`；replayable transition 分别从 exact Model/Tool binding 解析 closed plan，Kernel 在 occurrence issue 时冻结；
- Tool batch 结构校验是 replayable；没有 Host gate 或整批无可执行调用时直接放行，只有真实外部 admission 才创建 Effect；
- 所有 Tool 共享一个 Tool Effect topology；不建立第二 registry、静态 policy route 或每 Tool Process 分支；
- CompileFlow stored Process 冻结已解析 source；Local source 的语义变化形成新的 definition digest/process identity。只有 managed catalog 发布路径才显式使用 `ProcessRef.Version`；application implementation 的历史保留由部署者负责。
- Worker 仅注入 `metadata="effectId"`，作为 retry/reconcile 共享的稳定 idempotency key；不再依赖或模拟 `__cf_effect_attempt`，也不依赖 process-local `ActionExecutionContext`；
- 正常 Tool 成功与 reconcile confirmed result 使用同一 output schema validator；UNKNOWN 跨出 Effect 并交还 CompileFlow recovery；
- Tool executor 是同步 application adapter，deadline 为协作式；不能把 Java 线程强杀包装成保证。

### 10.3 静态 binding identity 与动态 step truth

Durable 必须同时保存两种不同速度的事实：

- `DurableAgentBindingIdentity`：digest 覆盖 Harness semantic capability digest、Agent contract、完整 Model universe、每个 Tool 的 provider/revision/source artifact/implementation/contract/policy digest，以及 Host 提供的 application deployment artifact digest；Runtime Generation 仅保留为诊断 provenance；
- 内部 `DurableAgentFrame`：binding digest、当前 committed `DurableStepEvidence`、portable reducer state、Run/deadline/request context 与当前 occurrence state；正文保存在不可变内容存储中。
- Process 只持有紧凑 `DurableAgentContinuation`；外部观察、观察时间与最终 continuation 分别有持久回执，恢复先读取回执，不因当前时钟改变已有观察的解释。

首个和后续每个 Provider Step 都执行 `prepareStep → materializeStep(effect) → admitStep → provider(effect)`。
Context、effective conversation、visible Tool subset、selected Model 与 options 可以在 static universe 内改变；
materialization 先提交 portable Step evidence，replay 不重新读取已提交 Step 的可变来源。每个 action 在 dispatch
前验证 persisted binding digest；历史 semantic deployment/action bean 不可用时失败关闭。同名 current
Model/Tool/Provider 不是历史 binding 的替代品；semantic capability digest 相同的后续 Runtime Generation
可以继续恢复。CompileFlow exact stored Process/source 仍是 Durable Kernel identity；Agent binding identity 是
Host 部署合同，不冒充 Process 身份或 JVM bytecode 自动 fingerprint。

### 10.4 与 Harness 的边界

Durable Run 的 canonical state 只在 CompileFlow Durable：

- 不从 Session 恢复 Process；
- 不让 Harness 和 Durable 同时 dispatch 同一 Tool；
- 可把开始/进度/终态投影到 Session 或产品事件，但投影失败不改变 Process truth；
- 用户通过 Product/Integration 发出 Wait Trigger 或新命令，不直接改 Kernel state。

当前 Preview 为 Run 冻结 semantic deployment binding，并在每个 Provider Step 边界重新 materialize
dynamic Context/Tool/Model/options；等价 capability 的后续 Runtime Generation 可恢复。Durable Tool gate
以闭合三态返回，`REQUIRE_APPROVAL` 冻结 exact call 后进入 CompileFlow Wait，并以 one-shot WaitToken
完成；它不在 policy Effect 中等待人。动态
materialization 是 Effect evidence，不在 replayable Action 中重跑外部 contributor。

最终候选先由 replayable reducer 做本地 schema/state 校验并冻结；`finalizationEffect` 以 manual recovery
调用历史 deployment 中的 gate，只提交闭合 decision；`reduceFinalization` 再无 I/O 地应用
`ACCEPT/CONTINUE/REJECT`。Gate 对象不持久化，失败/超时不伪造 decision，`CONTINUE` 提交 candidate 与
Runtime feedback 后回到下一次 Step materialization。

`longo-durable` 的资格需要同一候选的 PostgreSQL Kernel crash/race matrix、跨版本 CI、
Agent facade 端到端数据库 crash matrix、approval token 的 Product 保护映射/crash-reconnect、历史
deployment/definition/binding retention fixtures 与实际业务事务验证。在所声明范围的门禁完成前保持
**Preview/非 release reactor**。不能为了保留旧 API 而在 Agent 项目复制被 CompileFlow 删除的 registry。验证范围与入口见
[Durable 原生降级验证](../reference/DURABLE_CONFORMANCE.zh.md)。

## 11. Harness Capability、正交语义与 Product

| 能力 | Semantic owner / implementation | Harness 的责任 |
|---|---|---|
| Provider adapters | versioned adapter | 选择/绑定 `AgentModel`；adapter 显式映射 closed status |
| Skills | `longo-skills` | Skill 保持领域对象，由 Harness 组合 Context/Tool |
| Web Search | `longo-web-search`（incubating） | 来源/evidence owner 贡献 exact Tools；Host 保留 network authority、凭证与 adapter selection |
| MCP | `longo-mcp` | trusted client adapter 将协议能力投影到 typed services |
| ACP product interoperability | `longo-acp` | 编辑器/客户端经版本化协议调用 Native Coding Agent；ACP Session 显式映射 Host-owned Native Session，绝不贡献 delegation endpoint |
| Sandbox | Code 或其他 capability-owned backend | owner 在 Harness execution domain；第二 consumer 出现前不冻结 universal seam |
| Code | `longo-code` | 贡献受约束的代码工具和上下文，不扩展 Kernel loop |
| Governance | `longo-governance` policy owner | Harness 在 exact point 调用并消费决定 |
| Durable | CompileFlow recovery owner | Harness 暴露稳定 causal inputs；Durable 可作为 alternative host 驱动 |
| OTel | observation adapter | 只消费有界 event，不反向定义 domain schema |
| Credentials/auth | host service + Governance | Harness 消费已授权 resolver；Product 不把 secret 注入 prompt metadata |

不建立正式“Product Layer”公共框架。Product 可以是 CLI、IDE、Spring service、app server 或企业平台；它负责完整 Native Agent、UX、trust decision、安装源、`AgentProfile`、应用资源与 Runtime Generation。Profile 是 declarative composition manifest，不是领域模型或 executable plugin。动态 loader 若未来出现，是独立 Product Host 工程，不反向进入 Harness/Kernel contract。

## 12. 运行与资源边界

| 场景 | 架构答案 |
|---|---|
| 100k message session | Harness suffix projection；Kernel 只见本次 bounded context |
| image/file/audio/resource | 需验证端到端内容契约；不能只向 `AgentMessage` additive 加字段，Provider adapter 对不支持或有损投影 fail closed |
| 新 Provider finish reason | adapter 映射 UNKNOWN，Kernel fail closed |
| reasoning/private continuation 变化 | opaque evidence/continuation，永不进入控制语义 |
| 精确 path/network policy | Governance exact invocation，不修改 ToolSpec |
| 持久审批 | Durable Wait/Trigger 或 Governance store，不阻塞 Kernel thread |
| idempotency/reconcile | Durable EffectPolicy/Application，不进入 base Tool |
| 分布式 Session writer | Harness backend/lease 产品化；CAS conflict fail closed |
| crash-safe background agent | 选择 Durable host，不升级 Harness 承诺 |
| JSON 之外的 Tool protocol | 按实际支持的 Tool 输入形式验证独立 payload 契约；不把 message content 与 Tool 参数混成万能 part |
| 运行中 MCP/Skill/Agent discovery 变化 | 只进入下一 Step snapshot；当前 Step 保留原 schema/exact handler |
| Extension package/profile 无效 | 完整验证后才修改 builder；不存在半张 composition |
| native provider/code 变化 | 创建新 Runtime Generation/process；当前 JVM 不原位 hot swap |
| 第三方/Agent 生成扩展 | process/protocol 或 isolated generation；不因实现 Java interface 获得伪 sandbox |
| Durable 在新版本恢复 | 校验 runtime/artifact/contract/binding identity；同名新 provider 不冒充 historical binding |

## 13. 必须通过的故障矩阵

| 编号 | 注入点 | 必须结果 |
|---|---|---|
| M1 | unknown raw finish reason | no Tool/no final，MODEL failure/unknown |
| M2 | output limit response 包含 ToolCall | Tool body 0 次 |
| M3 | model synchronous untyped exception after possible dispatch | MODEL_OUTCOME_UNKNOWN |
| M4 | adapter explicit known failure | MODEL_FAILURE |
| T1 | WRITE dispatch 后 timeout/cancel/throw | UNKNOWN + STOP |
| T2 | input/output schema invalid | body 前/结果入 transcript 前 fail closed |
| T3 | multi-call 第一个 settle 后崩溃 | 第一个保留，其余修复 UNKNOWN，不重放 |
| H1 | assistant intent commit 后、Tool 前崩溃 | reopen UNKNOWN，body 不自动执行 |
| H2 | Tool business commit 后、result append 前崩溃 | reopen UNKNOWN，不重复业务写 |
| H3 | Session append response lost | 返回 commit unknown，按 ID/快照 reconcile |
| H4 | projection cut 进入 Tool batch | 输出仍保持 call/result closure |
| H5 | 100k session + 4k model context | 有界读取，session 可继续 |
| G1 | policy/approval exact args 改变 | 重新评估 exact invocation，不信任 ToolSpec risk |
| D1 | Durable external read 崩溃 | 除非显式 policy，不因 READ_ONLY 自动 replay |
| D2 | Durable WRITE outcome unknown | manual/retry/reconcile 按 Process EffectPolicy |
| D3 | Harness 与 Durable 同时启用 | 装配拒绝双 canonical executor |

发布验收见 [发布标准](../reference/RELEASE_CRITERIA.zh.md)。
