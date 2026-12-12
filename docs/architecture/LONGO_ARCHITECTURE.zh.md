# Longo 架构

[English](LONGO_ARCHITECTURE.md) | 简体中文

> 本文定义 Kernel、Harness、Product 的职责、能力组合与执行边界。发布资格见 [发布标准](../reference/RELEASE_CRITERIA.zh.md)，实际能力组合见 [能力与事实边界](../reference/CAPABILITY_COMPOSITION.zh.md)。

## 0. 定位与职责

Longo 将 Agent 的执行规则与应用所需的扩展能力分开。嵌入式 Agent、多轮助手和需要持久恢复的业务流程可以使用相同的执行规则，而不必使用相同的存储或部署方式。

| 层次 | 职责 |
|---|---|
| Product / Host（产品宿主） | 选择模型、能力、配置和可信应用资源，创建并关闭运行时。 |
| Harness（运行编排层） | 管理会话、输入、上下文和工具。每一步执行前确定并固定本步使用的配置。 |
| Kernel（内核） | 执行模型与工具循环，校验输入和结果、保证顺序、检查预算，并区分已知失败和结果未知。 |

能力模块负责具体实现，例如模型适配、Skills 和 MCP。Governance 提供策略及审批；可选的 CompileFlow Durable 集成通过原流程、Effect 和 Wait 恢复执行。这些职责各自独立，不意味着 Agent 又增加了几层运行时。

扩展包交付类型化能力，`HarnessExtension` 将这些能力提供给 Harness，但不是通用插件生命周期或服务查找器。内置能力与外部扩展使用同样的接口。协议 SDK 和具体实现依赖留在各自的适配模块，产品协议调用公开的运行时或产品接口。

已经开始执行的 Step 使用为它选定的绑定。配置变更只影响后续步骤。修改运行时代码需要创建新一代运行时；持久恢复则必须找到原部署及绑定。当前支持的能力组合见[能力说明](../reference/CAPABILITY_COMPOSITION.zh.md)，执行正确性与任务效果分别由[可靠性评测](../reference/ADVERSARIAL_RELIABILITY_BENCHMARK.zh.md)及 [HarnessBench](../reference/HARNESSBENCH.zh.md) 验证。

### 设计约束

- 模型和工具的声明与实际执行绑定分开。READ_ONLY 和 WRITE 仅描述外部影响，不代表确定性、线程安全或可重试性。
- 内核负责因果执行规则，Harness 负责会话连续性和步骤组合。
- 外部操作结果未知时，不能直接认定失败。Local 执行与 CompileFlow Durable 必须保留相同含义；能否自动重试取决于恢复契约。
- 只有实际能力需要时才增加类型明确的扩展接口。不建设万能激活上下文、中间件链或通用注册中心。
- 除非明确转移所有权，资源由创建它的应用负责关闭。组合能力不意味着接管资源。
- 优先扩展已有契约，不重复建设运行时、存储或执行路径。公共接口兼容性见[兼容性策略](../COMPATIBILITY_POLICY.zh.md)。

## 1. 执行规则

### 1.1 为什么循环需要执行规则

Agent 的基本循环很简单：

```text
model terminal response
  -> zero or more tool calls
  -> ordered tool results
  -> next model request or final answer
```

难点在于判断下一步能不能执行。模型可能只输出了半个工具调用；请求超时前，外部服务可能已经接收请求；用户也可能在结果到达时取消任务。运行时必须回答以下问题：

- 模型的最终响应是否完整、可用？工具调用是否确实来自该响应？
- 工具参数是否合法？宿主是否已批准这次具体调用？
- 工具是否可能已经执行？写入失败时，能否确认外部系统实际发生了什么？
- 每个已发出的工具调用是否都有对应结果，并保持原顺序？
- 模型提出的最终回答是否通过校验和宿主接纳？
- 截止时间、取消、预算和响应同时到达时，哪个决定先生效？

这些问题直接决定执行能否继续，因此由内核负责。模型适配器、会话存储或产品界面不能各自作出相互冲突的决定。

### 1.2 哪些职责属于内核

新增内核 API 前，先回答四个问题：

1. 所有正确运行的模型与工具循环都需要这个概念吗？
2. 它会改变下一步执行决定吗？
3. 如果放到内核外实现，会不会丢失某个执行时机，例如派发前或接纳前的检查？
4. 模型服务、界面、数据库和安全系统发生变化后，它的含义是否仍然成立？

只有四项均满足，才进入公共内核 API。跨模块协作类型放在负责该行为的包内，例如 `core.causal` 或 `core.interpreter`，而不是按访问级别建一个通用包。接口的支持级别见[兼容性策略](../COMPATIBILITY_POLICY.zh.md)。只有某类宿主需要的概念，就放在该宿主模块中。

模块与 Java 包的具体划分见 [Java 包结构](PACKAGE_LAYOUT.zh.md)。

### 1.3 执行与恢复保证

| 保证 | 负责组件 | 限制 |
|---|---|---|
| 单进程内执行顺序正确 | 内核 | 不负责进程崩溃恢复，也不自动重试外部操作 |
| 会话连续、历史记录一致 | Harness 及配置的会话存储 | 内存会话不支持跨重启恢复；保存历史不代表能恢复任意中断的外部操作 |
| 恢复运行中的流程及已发出的操作 | CompileFlow Durable | 不管理会话分支、界面历史或产品状态 |

根据应用需要的恢复能力选择执行方式。例如，保存对话可以让用户重新打开历史，但并不能确认一个中断的付款请求是否已经成功。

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

产品宿主或应用负责装配运行时。Harness 为每一步准备所需能力，内核执行这一步。集成模块提供具体能力，治理模块检查权限，Durable 则借助 CompileFlow 提供另一种执行方式。它们不需要再运行一套模型与工具循环。

Maven 依赖体现了这些职责：

- `longo-api` 只依赖 JDK。
- `longo-core` 依赖 API、Longo 自带的 Protocol 模块、离线 JSON Schema/Jackson 和 SLF4J API，具体见 [Core POM](../../longo-core/pom.xml)。Protocol 负责编解码，不管理连接、请求身份或产品生命周期。
- `longo-harness` 使用 API、Core 和 Protocol，提供类型明确的扩展接口、会话管理及每步配置。Core 不反向依赖 Harness 或 Extension。
- 各能力模块实现相应的 Harness 接口。Harness 不依赖 MCP、A2A、Docker 或浏览器 SDK。
- `longo-extension` 依赖 Harness，将已经构造好的能力对象及宿主解析出的制品信息装配进运行时。Harness 不依赖 Extension。
- Governance 提供针对具体调用的准入检查，面向模型的 `ToolSpec` 不携带安全权限。
- Durable 集成依赖 CompileFlow 公共 API，CompileFlow 不反向依赖 Longo。
- 宿主选择安装来源、可信配置、模型及运行时版本。Profile 描述配置，Harness 不负责安装扩展或解析依赖版本。
- MCP、ACP、Spring AI、OpenTelemetry 和模型 SDK 留在各自的集成模块中。ACP 将兼容的编辑器客户端接入编码运行时，外部协议不会替代 Longo 的执行规则。

### 2.1 执行器、Harness 与 Durable 的关系

```text
                  Causal Contract evidence
                              ▲
                              │
AgentLoopRunner ─ current reducer/boundaries ─ AgentHarness
                              │
                              └─ Durable certified host/lowering
                                   (CompileFlow drives execution, without wrapping the full Agent loop)
```

- Direct 和 Harness 使用同一个 `AgentLoopRunner`。Harness 提供项目内部的 `CausalCommitter`，在固定的执行时机读取、保存会话记录。
- 每一步开始前，Harness 解析 `HarnessStepSnapshot`，固定本步使用的模型、工具和上下文。内核使用这些绑定，不负责发现扩展。
- Durable 使用 CompileFlow Process，而不是将整个 `AgentLoopRunner` 包起来执行。它遵循相同的因果规则，但采用独立的解释方式，并有单独的恢复测试。
- 持久执行将 Agent 的各项操作映射到内置流程定义的 Action，不针对每个 Agent 或请求重新生成流程。CompileFlow 负责记录流程位置并恢复原操作。
- 产品可以在会话中展示 Durable 的运行结果，但不能把这一展示数据当成恢复状态的来源。

### 2.2 运行时与部署身份

宿主选择运行时版本和部署实例。`HarnessRuntimeIdentity` 标识能力配置，步骤摘要标识本次执行所用的输入与绑定；两者都不能单独代表整个部署的全部制品。

Durable 恢复时还要核对原部署制品和执行绑定。配置和技能是有大小限制的数据；宿主构造原生能力，由独立进程或协议执行外部操作。详见 [Harness 契约](HARNESS_CONTRACT.zh.md)。

## 3. 内核契约

### 3.1 契约与执行器

`longo-core` 包含进程内执行器及其遵循的执行规则。

- 内核契约定义操作标识、执行顺序、结果校验、不确定状态、上限及并发控制如何生效。
- `AgentLoopRunner` 实现当前的模型与工具循环、批次执行、运行中补充输入、执行阶段、线程调度和校验。

其他执行器，包括 Durable，即使调度和存储方式不同，也必须遵守相同的执行规则。详见[内核契约](KERNEL_CONTRACT.zh.md)。

### 3.2 必须遵守的规则

每个执行器都必须保证：

1. 流式片段只用于临时观察，执行以模型最终确认的响应为准。
2. 模型终态只有明确列出的取值，无法识别的状态不能视为成功。
3. 消息和外部操作的标识保持稳定。
4. 已发出、待处理、已结算和结果未知的操作都不能丢失记录或缺少对应关系。
5. 展示给模型的契约与实际执行使用的绑定保持一致。
6. 工具派发和结果接纳之前完成契约校验。
7. 区分可能主动修改外部状态的操作和只读操作。
8. 记录操作是否可能已经开始，保留未知结果，不静默重放。
9. 明确截止时间、预算、取消、控制请求接纳、操作结算及最终结果接纳的先后关系。
10. 工具调用准入和最终回答准入各只有一个检查入口。
11. 每次 Run 只有一个最终运行结果。
12. 观察数据有明确上限，观察者不能改变执行结果。

`READ_ONLY / WRITE`、JSON Schema、同步工具批次、`AgentLoopState.Phase` 和当前状态归约逻辑都是具体实现。同步 API 仍要求每次工具调用均有对应结算结果，按原调用顺序记录后才进入下一次模型请求。如果以后增加异步执行器，需要明确的操作生命周期及对应测试，不能直接改变已有会话记录的含义。

### 3.3 不属于内核的职责

以下功能由内核之外的模块负责：

- 会话、对话树和分支；
- 记忆、检索和上下文压缩；
- 上下文来源的发现及生命周期；
- 角色、租户、访问控制、风险、审批、审计及证明；
- 持久重试、结果核验、补偿、租约和工作进程；
- 模型路由、降级、凭据和限流；
- 沙箱、工作区、终端和补丁；
- 技能、MCP、A2A、多 Agent 和子 Agent；
- OpenTelemetry 导出器或特定版本的语义约定；
- 通用插件、依赖注入、钩子及中间件框架；
- 后台调度、队列、HTTP 和界面行为。

### 3.4 扩展设计

执行决策使用明确的接口。不要引入 `Manager/Coordinator/PluginContext` 之类的万能接口，不允许观察器改变控制流，也不要让多个中间件共同控制一次工具派发。避免通过 `Map<String,Object>` 中的特殊键隐式控制执行。具体模型 SDK、Durable 和产品对象不进入内核 API。

会话检查点不等于操作恰好执行一次。它保存已确认的对话记录，无法替代外部服务自身的执行凭证。

## 4. 模型响应与调用失败

### 4.1 模型终态契约

`ModelResponse` 使用与具体模型服务无关的封闭状态枚举，见 [ModelResponseStatus](../../longo-api/src/main/java/io/github/ohyusu/longo/api/model/ModelResponseStatus.java)：

```java
public enum ModelResponseStatus {
    COMPLETE,
    INCOMPLETE,
    REJECTED,
    UNKNOWN
}
```

只有 COMPLETE 允许派发工具或接纳最终回答。INCOMPLETE 表示输出或上下文达到上限；REJECTED 表示已知的拒绝或无效响应；UNKNOWN 表示适配器无法确认终态。原始结束原因另作有界证据保存，不直接参与内核控制。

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

适配器必须明确映射结束原因。无法识别的原因不能被当成最终回答，截断的工具参数不能进入处理函数。

### 4.2 模型调用失败

`ModelFailureKind` 描述一次未成功的调用能够确认的结果，不负责决定是否重试。

```java
public enum ModelFailureKind {
    KNOWN_FAILURE,
    UNKNOWN
}
```

能够确认调用未成功时，适配器返回 `KNOWN_FAILURE`；这并不自动意味着没有产生费用或可以安全重试。无法确认模型服务是否接收请求、计费、返回响应或执行其托管操作时，返回 `UNKNOWN`。

模型调用可能已经开始后，未分类异常、超时或取消都不能证明调用从未执行。运行时保留这一不确定性，以 `MODEL_OUTCOME_UNKNOWN` 表示（除非其他明确的控制决定结束本次 Run）。内核不自动重试模型调用。

适配器可以报告稳定的错误码和服务端建议的最短等待时间。是否允许再次发起实际请求，由宿主策略和剩余预算决定。详见[模型调用计量指南](../guides/model-attempt-accounting.zh.md)。

## 5. 工具及外部操作

### 5.1 工具、策略与恢复

`Tool` 定义应用能够执行的操作及其输入输出。治理模块决定某个调用者是否有权执行这次具体调用；Durable 宿主决定中断后如何恢复原操作。嵌入式 Local 运行不会因为使用相同工具声明而自动获得持久恢复能力。

### 5.2 工具声明

[ToolSpec](../../longo-api/src/main/java/io/github/ohyusu/longo/api/tool/ToolSpec.java) 只提供模型需要看到的工具声明：

```text
name
description
inputContract: JsonSchema | FreeForm
outputSchemaDialect
optional outputJsonSchema
```

输入可以采用 JSON Schema，也可以是带可选语法约束的自由文本。适配器必须在发起请求前拒绝无法表达的输入形式。外部影响类型、风险、审批、能力、恢复、补偿、并发和超时都属于执行或策略层，不放进模型侧的工具声明。

### 5.3 可执行工具

```java
public final class Tool {
    ToolSpec spec();
    EffectKind effectKind();
    Duration timeout();
    boolean completesRun();
    ToolHandler handler();
}

public enum EffectKind {
    READ_ONLY,
    WRITE
}
```

上面展示的是公开访问方法，并非完整 Java 实现。详见 [Tool](../../longo-api/src/main/java/io/github/ohyusu/longo/api/Tool.java)。

- `WRITE` 可能修改业务状态。操作可能已经派发、但无法确认结果时，返回 `UNKNOWN + STOP`。
- `READ_ONLY` 只表示不主动修改业务状态，不代表确定性、零成本、幂等、线程安全或可重放。
- 外部影响类型描述最终装配好的处理函数。如果审批或审计装饰器失败，应按实际结果分类，不能把未知操作写成已知拒绝。
- 内核在实际进入工具处理函数前再次检查已接纳的取消和截止时间；进入执行器队列不代表处理函数已经开始。内核不根据 `READ_ONLY` 推断重试或并发安全。工具批次默认串行；宿主可以显式允许指定的连续只读工具在并发上限内执行。结束型工具不加入并发组，结果仍按原调用顺序记录。
- 设置 `completesRun()` 的工具可以用通过接纳检查的成功纯文本结果结束本次 Run。结果未知和 STOP 仍遵循原规则。

### 5.4 工具结果

`ToolResult` 分别记录外部操作的结果和循环是否继续。它还通过 `ResultAdmission` 记录本地结果校验。结果校验不通过，不能据此认定外部操作失败。

```text
Outcome:     SUCCEEDED | KNOWN_FAILURE | UNKNOWN
Disposition: CONTINUE  | STOP
```

- `UNKNOWN` 必须搭配 `STOP`。
- WRITE 可能已经派发后，未分类异常、超时或取消都会使结果未知，除非适配器能够确认原操作结果。
- 派发前发现 schema 错误、工具不存在或权限拒绝，属于已知失败；业务处理函数没有执行。
- 成功输出须通过输出 schema 校验后才能被接纳进会话记录。
- Local 执行不会自动重放同一次调用。

## 6. 公共 API

### 6.1 Agent 定义与单次执行预算

`Agent` 是可重复使用的定义，包含标识、版本、指令、模型、工具、输出契约及与具体模型服务无关的选项。它的有界 metadata 用于应用注解，不授予权限，也不参与 Agent 的规范契约摘要。模型服务特有行为使用类型明确的选项和能力，工作区由宿主另行绑定。

执行预算属于每次请求，而不是可复用的 Agent。例如：

```java
runner.start(agent, request.withLimits(limits));
```

`RunLimits` 限制模型调用轮次、工具调用次数、运行时长、输入消息数和字符数、输出字符数、输入与输出 token 及报告费用。token 和费用检查遵循配置的用量证据策略；仅凭服务端报告的用量，无法保证派发前的费用上限。事件缓冲及交付另有执行器限制。宿主可以施加更严格的上限。

`AgentRequest` 包含不可变的 USER 消息、有界请求 metadata 和本次调用的预算。`SessionId` 由会话 API 携带，不属于内核请求。

### 6.2 API 演进

公共类型 `AgentMessage`、`ModelCapabilities`、`ToolSpec` 和 `RunLimits` 采用带明确构造方式的 final class。这样增加字段时，不必把所有字段暴露在 record 的规范构造器中。

`AgentId`、`RunId`、`TurnId`、`MessageId`、`ToolCallId`、`ModelUsage` 及游标等取值稳定的小对象可以继续使用 record。`ToolResult` 分开保存操作结果、结果接纳、循环是否继续及 `ToolResultPayload`。

`AgentMessage` 使用有序的 `MessageContent`，工具结果使用范围更窄的 `ToolResultPayload`。新增内容类型时，须在消息校验、步骤摘要、Session/Durable 编解码以及相关模型适配器中保留顺序、内容权限、资源标识、大小限制及无损映射。不要用一个万能内容类型替代这些具体契约。兼容性见[兼容性策略](../COMPATIBILITY_POLICY.zh.md)。

### 6.3 稳定终止分类

内核通过 `RunTermination` 说明执行为何结束：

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

可选模块通过自己的 `reasonCode` 补充具体原因，而不是将各产品或能力的错误都加入这个枚举。

### 6.4 事件

执行、会话、审批、证明及产品模块使用统一的有界事件格式，并各自定义事件代码。观察器故障与执行隔离；观察器可以展示进度或已结算的结果，但不能决定工具是否执行，也不能改变运行终态。原始 Agent 事件可能包含模型正文、工具参数及服务商属性，并非脱敏后的遥测格式。导出时应使用 [OpenTelemetry 投影](../reference/OPENTELEMETRY.zh.md) 或经过明确审查的观察器。

## 7. 内核实现

### 7.1 内部包结构

`longo-core` 的内部包将执行规则与具体执行方式分开：

- `core.causal` 实现标识与会话记录校验、契约检查、结果分类、上限及执行决策。
- `core.interpreter` 实现 `AgentLoopRunner`、执行阶段、工具批次、运行中输入队列、异步调用边界、资源许可及事件交付。

内核不开放通用解释器插件 SPI，也不引入统一的 Command/Effect 框架。当前 Java 执行路径可以直接调试，保留普通调用栈。

### 7.2 执行记录的保存时机

如果等工具执行完才保存历史，就会留下一个缺口：外部操作可能已经发生，但原调用意图还没有保存。为解决这个问题，执行器为每次 Run 接受一个项目内部的 `CausalCommitter`，在固定时机调用。它提供以下操作：

```text
loadPrior(defaultHistoryLimit, sourceHistoryLimit)
commitInput(admitted caller messages)
commitToolIntent(assistant ToolCall message, exact dispatch plan)
commitToolResult(settled ToolResult message)
commitFinal(admitted final assistant message)
commitContinuation(provisional candidate + runtime-owned feedback)
```

Direct 执行使用空实现，Harness 使用会话提交器。如果明确选择了上下文投影，读取的原历史窗口可以大于最终模型请求所能容纳的范围；投影后的最终请求仍须满足自己的限制。这是内部协作接口，不是开放给应用的扩展钩子。

工具执行遵循以下顺序：

```text
model terminal response
-> validate status and response shape
-> preflight batch: binding, arguments, limits, admission
-> commit ToolCall intent and dispatch plan
   -> rejected/truncated batch: no executable handler;
      commit the corresponding failure/skipped results
   -> accepted batch: dispatch one serial or approved read group;
      classify, validate and commit results in call order
-> close the batch
-> stop, complete, or prepare the next model request
```

调用意图记录哪些工具可以执行，以及哪些连续只读调用可以并发。上一组结算后才允许后续串行组开始。如果模型响应不完整，包含截断的工具调用，则记录对应拒绝结果，而不是执行这些调用。

对于模型提出的最终回答：

```text
complete model response without calls
-> validate output schema and local state transition
-> FinalizationGate
   -> ACCEPT: commit final; complete unless admitted input continues the Run
   -> CONTINUE: atomically commit provisional candidate + runtime feedback
   -> REJECT: REJECTED without an accepted final commit
```

`FinalizationGate` 决定候选回答能否被正式接纳。如果已接纳的运行中输入可以在该时机消费，同一个 Run 还可以继续。成功的结束型工具则使用自己的完成路径。

模型的流式文本是临时展示数据，可能在最终校验前已经可见。如果业务要求审批前不可见，展示层必须先隐藏这些片段。拒绝最终回答可以阻止它成为正式输出，但不能撤回已经展示的文字。见 `AgentLoopRunnerConformanceTest.finalAdmissionBlocksTheCandidateFromTheFinalResult` 及[提交接口](../../longo-core/src/main/java/io/github/ohyusu/longo/core/interpreter/CausalCommitter.java)。

### 7.3 工具与最终结果的准入

宿主有两个决策入口：

```text
ToolAdmissionGate
  after exact binding, argument/schema and batch validation
  before executable tool dispatch

FinalizationGate
  after final candidate/schema/state-transition validation
  before accepting the final candidate
```

每个入口只负责一次决策，不是能够重写调用或候选回答的中间件链。例如，如果把审批放到 WRITE 处理函数内部，审批超时时，内核便难以区分是业务请求尚未发出，还是请求已经到达目标系统。因此审批应放在工具派发前。

明确拒绝时返回 `REJECTED`。入口本身抛出异常、返回无效决策或超时，按该入口故障分类为 `HOST_FAILURE`；取消保留自己的分类。批次预检查时获得的批准不是目标资源的权限租约。如果资源需要当前权限，应用必须在实际外部操作前再次检查。

详见 [ToolAdmissionGate](../../longo-api/src/main/java/io/github/ohyusu/longo/api/admission/ToolAdmissionGate.java) 和 [FinalizationGate](../../longo-api/src/main/java/io/github/ohyusu/longo/api/admission/FinalizationGate.java)。

## 8. Harness 能力装配与会话

Harness 为执行循环准备会话历史、所选模型、工具和上下文。应用提供具体能力，Harness 通过 Java 接口组合这些能力。

```text
Application / Product Host
    -> construct and register capabilities
    -> Harness: session history, model, context, tools
    -> immutable step snapshot
    -> Kernel: execute the selected model and tools
```

`HarnessExtension` 将已经构造好的能力打包供注册使用，它不是插件容器。例如，MCP 适配器与应用使用同一个 `ToolProvider` 接口提供工具。ACP 客户端则通过公开会话接口接入。

### 8.1 主要职责

Harness 负责：

- 注册类型明确的能力接口，检查它们能否正确组合；
- 选择模型和选项，装配上下文，选择可见工具，并保留实际执行绑定；
- 为每次模型请求创建不可变的 `HarnessStepSnapshot`，保留本批使用的工具对象，直到该批结算；
- 通过 `HarnessRuntimeIdentity` 标识运行时配置，通过步骤摘要标识每步执行；
- 管理会话标识、版本化历史分页、乐观追加、排队输入及中断记录的修复；
- 使用会话存储时，保存已接纳的用户消息、派发前的工具调用意图、按序结算的结果及正式最终回答；
- 将有上限的历史和临时上下文组装为请求，报告并发写冲突或提交结果未知。

内核仍负责校验执行记录，并完整结算每个工具批次。Resource 和 Prompt 需要各自明确的适配契约，不会自动成为上下文或工具。

### 8.2 职责范围之外的功能

协议客户端、OAuth、进程启动、容器引擎、浏览器及 LSP 的具体实现放在 Harness 外部。只有多个独立实现确实需要相同契约时，才提取通用执行环境接口。

Harness 不扫描任意 classpath，不下载扩展包、不解析版本依赖、不热加载 Java 代码，也不提供依赖注入、通用注册中心、事件总线或中间件链。ClassLoader、JPMS 和 JavaScript VM 不构成 Longo 的安全沙箱。

Harness 也不负责业务授权、租户身份、持久重试、补偿、分布式租约、多写入者历史合并、产品分支或界面状态。保存的会话不是暂停中的 Run：重新打开会话会检查并修复中断记录，但不会自动重放模型或工具。需要跨进程故障恢复时，应选择 Durable。

### 8.3 模块与依赖

```text
Product / resolved configuration
             │
             ▼
 Extension Package/Harness Face ─► typed capability objects
             │                       built-in / skills / MCP
             ▼
       Typed Harness Services
             │
             ▼
            Kernel
```

`longo-harness` 提供会话管理、上下文装配、压缩、输入处理、能力接口及其校验、运行时和步骤标识。它为 Core 准备本步真正使用的输入。

`longo-extension` 依赖 Harness，将已经创建的能力对象、描述信息及宿主解析的制品信息组装起来。Harness 不反向依赖 Extension。

现有独立模块例如：

```text
longo-skills
longo-web-search
longo-mcp
longo-acp
longo-code
```

ACP 适配器通过共同 Session API 提供客户端接入，不是新的工具来源。MCP 客户端则实现 Harness 的工具提供接口。这些模块的协议 SDK 不进入 Harness 或 Core。

### 8.4 能力接口的职责

设计能力接口时，先明确它能够做什么：

```text
PROVIDE  Supply bounded facts, options or executable bindings
SELECT   Choose one binding from an approved set
PROJECT  Derive a consumer-visible view under explicit rules
DECIDE   Make a decision at a defined execution boundary
OBSERVE  Read committed facts without changing them
```

这五种职责用于解释组合规则，并不对应一套通用接口继承体系。代码使用 `ToolProvider`、`ContextContributor`、`ToolExposurePolicy`、`SessionStore`、`ToolAdmissionGate` 等具体接口，避免通过字符串查找服务、未经检查的强制转换或万能中间件。

内置工具来源和外部工具来源遵循相同契约。每个接口定义自己的运行时、会话、步骤或调用范围，扩展不能随意访问全局可变状态。

### 8.5 扩展注册与标识

```text
resolve Product/Profile plan
  -> Host resolves exact artifact bytes/source/digest
  -> construct application-owned typed capability objects
  -> validate all longo-extension/provider identities and bounds
  -> deterministic explicit startup assembly
  -> create Runtime Generation identity
  -> each Step materializes dynamic values into a new immutable snapshot
```

`HarnessExtension` 包含描述信息和明确的类型化能力对象。它不提供通用安装回调、依赖查找、热加载、卸载或沙箱生命周期。客户端和其他资源由宿主构造。

`ExtensionPackageManifest` 描述扩展包标识、API 兼容性和具名入口，但不授予执行权限。宿主计算 `ResolvedExtensionArtifact` 的来源和摘要。修改 builder 前应校验完整输入，避免某个扩展被拒绝后留下部分注册。

区分两种标识：

- 运行时版本：宿主部署的运行时及已经固定的能力配置。更换 Java 实现或依赖，需要新的运行时版本或进程。
- 步骤快照：本步的上下文、所选模型、选项、可见工具、执行绑定和问题记录。动态发现只影响后续步骤，不修改已经发出的请求。

Spring 应用更新原生代码时重新部署即可。ClassLoader、JPMS 和 PF4J 不是安全隔离方式，也不是 Longo 的公共扩展 API。

### 8.6 能力接口与 Step 快照

下面是 Harness 的三个能力接口（示例省略 import）：

```java
interface ContextContributor {
    ContributionIdentity identity();
    CompletionStage<List<ContextItem>> contribute(HarnessStepContext context);
}

interface ToolProvider {
    ContributionIdentity identity();
    CompletionStage<List<Tool>> tools(HarnessStepContext context);
}

interface ToolExposurePolicy {
    ContributionIdentity identity();
    CompletionStage<Set<String>> exposedToolNames(
        List<ToolSpec> tools, HarnessStepContext context);
}
```

Harness 构造时固定各能力的标识，能力返回的数据可以随步骤变化。`HarnessStepContext` 提供有上限的运行、会话、步骤信息、请求元数据、截止时间及取消状态，而不是服务查找器。除非明确转移所有权，注册的能力只是借用宿主资源。

有序执行的 `ContextProjector` 可以裁剪或转换普通上下文，但不能增加、删除或替换规范的首条 SYSTEM 消息，也不能在其他位置插入 SYSTEM。Harness 在每次投影后及固定快照前校验会话记录。可选能力失败时生成有大小限制的 `StepProblem`，保存稳定错误码、提供方标识及异常类型摘要，不保存原始异常文本。

下图展示输入和检查过程，不表示所有回调的精确执行顺序：

```text
bounded closed session history + admitted user input
+ ContextContributors / ContextProjectors
+ selected model / options
+ static Agent tools + ToolProviders
    -> validate bounds, names, contracts and bindings
    -> intersect exposure policy results
    -> bind runtime identity
    -> immutable HarnessStepSnapshot + exact Tool objects
    -> exact ModelRequest
```

每项工具可见性策略都收到相同的完整不可变工具声明，只能按原名称保留或隐藏工具。Harness 取各策略的交集，保持原顺序和执行绑定。隐藏的工具同时从模型请求及可执行绑定中移除。策略不能新增、改名、重写、重排、包装或执行工具。返回 null、无效名称或策略失败时拒绝本步。

工具重名、契约无效、超限或必需能力失败，都会在模型派发前拒绝本步。只有宿主明确注册为可选的能力才可以缺失。技能、仓库文本及远端资源使用 CONTEXT，不具有 SYSTEM 权限。动态发现只影响后续步骤，本批执行使用展示给本次模型请求的原工具对象。

详见 [ContextContributor](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/context/ContextContributor.java)、[ToolProvider](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/tool/ToolProvider.java) 和 [ToolExposurePolicy](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/tool/ToolExposurePolicy.java)。

### 8.7 组合规则

组合规则取决于具体接口。提供方只贡献自己的数据或绑定；选择器从已经批准的候选中选择一个绑定，而不是后注册者覆盖前者。投影器必须根据原契约检查输出；用于缩小范围的策略只能移除项目。决策入口拒绝无效决定，观察器不能影响执行。

例如，多个 `ContextProjector` 可以按明确顺序执行，而多项工具审批策略应在治理模块内组合成一个 `ToolAdmissionGate`。它们的组合规则不同，不需要通用事件总线或回调链。

### 8.8 信任与执行位置

| 能力类型 | 执行位置 | 安全边界 |
|---|---|---|
| 可信 Java 实现 | 宿主 JVM 内 | 使用 JVM 进程权限，由宿主显式装配 |
| 外部能力 | 独立进程或协议 | 可信适配器暴露具体接口，不向外部提供宿主运行时上下文 |
| ACP 或 App Server 客户端 | 协议对端 | 调用公开会话或产品 API |
| Agent 生成或不可信代码 | 宿主选择的隔离执行环境 | 不能仅因实现 Java 接口就加载进共享 JVM |

制品标识、信任、权限及执行位置是不同的概念。类加载器或模块系统负责组织代码，不是安全沙箱。代码命令的执行方式见[执行可靠性](../reference/EXECUTION_RELIABILITY.zh.md)。

### 8.9 宿主配置

宿主配置选择已安装制品、协议来源、配置引用及模型服务。它是声明式数据，不是可执行插件代码，也不是内核类型。当前宿主接收已经解析好的配置，不需要通用配置包管理器或动态加载器。

### 8.10 资源与协议集成

资源发现、提示词模板和远端 Agent 委托需要各自的契约。发现资源不等于自动把内容放进上下文，远端提示词也不能当作 SYSTEM 指令。只有不同适配器证实了共同的行为，才提取共享 Java 接口。当前 Harness 没有公开的远端 Agent 委托能力。

[MCP 客户端](../../integrations/longo-mcp/README.zh.md) 针对 `2026-07-28` stdio 协议提供有明确上限的 Local READ 工具能力。不提供 Resources/Prompts 权限接口、Tasks、WRITE 或持久 MRTR 恢复。可选且未发布的 `longo-mcp-conformance` 模块直接测试固定版本的官方 TypeScript SDK v2 对端；覆盖更广协议行为，不代表这些能力已经由客户端开放。MCP Tasks 和 A2A Task 也不是 CompileFlow Durable 操作。

Code 的命令执行机制与上述接口分开。`CommandRunner` 选择普通宿主进程、本地操作系统沙箱或已配置的 OCI 后端。只有独立使用方证实了共同的行为，才提取通用 Harness 执行环境接口。当前 OCI 执行域生命周期及清理证据要求见[执行可靠性契约](../reference/EXECUTION_RELIABILITY.zh.md)。

### 8.11 会话历史与模型上下文

会话保存已提交的对话记录。每次模型请求只使用其中一段有上限的历史，再加上当前指令及临时上下文。

```text
fresh SYSTEM from current Agent definition
+ bounded closed conversation tail
+ current USER request
+ ephemeral CONTEXT
```

`maxInputMessages` 较小，不意味着无法打开历史较长的会话；它限制的是投影后的模型请求。历史组装器有界读取快照后缀，保持完整工具调用与结果的对应关系。使用前先修复中断记录。临时上下文不会自动追加进规范会话；宿主需要审计时可以另存来源或快照。不可信的仓库指令以 CONTEXT 进入请求。

默认路径不会为了压缩历史而调用模型。上下文压缩及显式检索、摘要准备是可选 Harness 能力，不是内核要求。

### 8.12 中断工具批次的处理

使用会话存储时，正常工具执行过程如下：

1. 根据观察到的会话版本，原子追加已接纳的 USER 输入。
2. 调用模型，校验终态响应、工具调用标识、参数及批次上限。
3. 在任何工具处理函数开始前，提交助手工具调用意图**及执行计划**。
4. 按串行组或明确允许并发的只读组执行工具，并按模型调用顺序追加结算结果。
5. 完整结算批次后，才进行下一次模型请求；或者在最终结果接纳边界提交正式回答。

重新打开中断会话时，`SessionCausalCommitter` 校验已有记录并读取保存的 `ToolDispatchPlan`。已提交的结果保持不变。如果首个未结算调用允许派发，则它所属的执行组可能已经开始，组内未结算调用记录为 `TOOL_OUTCOME_UNKNOWN`，后续组记录为 `TOOL_NOT_STARTED`。如果首个未结算调用本身不允许派发，则剩余调用均记录为 `TOOL_NOT_STARTED`。如果执行计划缺失或无效，以 `session.invalid-transcript` 拒绝，不猜测哪些调用执行过。

修复按原顺序补齐记录，随后以 `session.unresolved-tool-outcome` 停止。重新打开会话不会调用模型或工具。核实结果未知的操作后，显式提交新请求才能继续。这是一次新的 Run，不是重放原 Run。

如果会话追加响应丢失，提交结果仍不确定。先通过原消息标识及已提交快照核实，再决定后续操作，不盲目重复追加。

详见 [SessionCausalCommitter](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/SessionCausalCommitter.java)。

### 8.13 会话存储

[SessionStore](../../longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/SessionStore.java) 提供以下接口：

- `head(sessionId)` 读取当前已提交的头部信息。
- `page(cursor, maxEntries)` 读取有明确条数上限、绑定到原版本的分页。
- `append(sessionId, expectedVersion, entries)` 使用乐观版本检查原子追加记录，返回有大小限制的 `SessionCommit`。

记录序号连续，消息标识在同一会话内唯一。即使内容相同，重复消息标识也会被拒绝。结果未知的提交与确认未提交的拒绝是不同情况。

文件实现先同步临时文件，再原子替换目标文件，并在平台支持时同步父目录。目录同步失败时，替换可能已经发生，不能盲目重试。Windows 的默认 JDK 文件系统实现不保证目录项在断电后仍然存在。如果业务要求这一保证，应选择并验证合适的存储后端。

参见[文件会话存储](../../sessions/longo-session-file/README.zh.md)和 [PostgreSQL 会话存储](../reference/POSTGRES_SESSION.zh.md)。内核 API 不依赖这些数据库或文件系统实现。

### 8.14 模型接入方式

Longo 通过 `AgentModel` 接收模型请求、响应及流式观察。应用可以选择原生适配器、Spring AI 的 `ChatModel` 桥接，或者直接实现该接口。

- 原生 OpenAI Responses 保留续接数据、工具调用标识、按索引关联的流事件及服务端报告用量。适配器在自己的服务视图中关闭 SDK 重试。
- 原生 DeepSeek 实现 Chat Completions 协议，包括工具轮中服务端私有推理续接。
- Spring AI 负责可选的请求映射和传输。Longo 不使用 Spring 的 ChatClient、Advisor、Memory 或工具循环。严格物理调用计量要求宿主核实 SDK 重试、传输重放、重定向和嵌套模型调用均已禁用。借用 OpenAI SDK 或 ChatModel 默认拒绝严格计量派发，须经验证后显式声明 `singlePhysicalAttemptGuaranteed()`。
- 自定义适配器必须遵循同样的执行、终态、标识及用量契约。

内置 OpenAI、Zhipu 和 Anthropic 模型包使用受控传输。相关协议回放验证请求次数，但不能证明派发后的失败或取消没有产生外部影响。

工具执行、会话、上下文及结果分类由 Longo 负责，不由模型适配器替代。工具发现或搜索通过 Harness 能力为下一步准备可见工具，不另建工具注册中心。

详见[模型适配器一致性验证](../reference/PROVIDER_CONFORMANCE.zh.md)。

## 9. 治理

### 9.1 主要职责

Governance 根据策略、操作者、租户、授权范围及审批有效期，检查一次具体工具调用。部署准入可以通过清单检查 Agent 契约。步骤证明记录规范 Agent 契约及 `HarnessStepSnapshot.digest()`。治理模块保留相应的审计和失败记录。宿主通过 `AgentRunnerOptions` 接入 API 的 `FinalizationGate`，例如证据缺失时返回 `FinalizationDecision.reject("missing.evidence", "Evidence required")`。若未配置，内核在该关口接受已通过既有校验的候选。

面向模型的 `ToolSpec` 只描述工具，不包含应用的风险或审批策略。

### 9.2 组合方式

将工具策略和审批组合为一个 `ToolAdmissionGate`，在校验后、派发前作出决定；将最终输出检查组合为一个 `FinalizationGate`。产品需要检查输入权限时，在启动内核前完成。审计订阅事件或保存步骤证明，不改变执行决定。

Durable 执行中的审批可以进入 CompileFlow Wait，随后通过原触发机制恢复。不要在外部操作回调中阻塞等待用户，也不要把进程内 Future 当作持久化状态。

## 10. 持久执行

### 10.1 流程执行与恢复

CompileFlow 定义 Process Action 的执行与恢复方式。Action 使用 `ActionExecution.REPLAYABLE` 或 `EFFECT`；`EffectPolicy` 描述人工处理、重试或核验恢复，包括次数、等待时间、恢复截止时间及核验 Action。流程可以在发出外部操作前解析 `EffectRecoveryPlan`，选定的计划随该次操作固定。

Longo 使用两个内置 TBBPM 流程定义。普通 Durable Run（包括未启用 Context 或 Child 控制器的 Managed 会话）使用 `durable-agent`；启用任一控制器的 Managed 会话使用 `durable-agent-managed-v1`，仅已启用的控制器参与执行。普通启动使用 `ProcessDefinition.Classpath`，准备后的启动则使用保留了确切源码的 Inline 定义。CompileFlow 根据该定义驱动原 Run。Agent 契约不依赖 BPMN 或 TBBPM 的语法。

### 10.2 将 Agent 操作映射为流程 Action

Durable 模块复用内置流程定义，不针对每个 Agent、工具集合或请求生成新流程。`DurableAgentDeployment` 提供 Agent、借用的 Harness、已经批准的模型和工具绑定及部署标识；`AgentRequest` 提供本次输入。保存的续接状态与帧引用确切的绑定。

```text
deterministic prepare/admit/reduce/finalize steps
    -> Action execution="replayable"

Harness Step materialization
model request
External tool call (including external reads)
external FinalizationGate decision
    -> Action execution="effect"
       + occurrence-frozen EffectRecoveryPlan
```

- 只有无外部依赖的确定性计算可以重放。`READ_ONLY` 不代表可重放：外部读取也可能产生费用、随时间变化或返回不同结果。
- 模型和工具调用属于 Effect，默认采用人工恢复。自动恢复需要原 `DurableModelBinding` 或 `DurableToolBinding` 及其明确配置的恢复契约。
- 工具批次的结构校验可以重放。没有宿主准入检查或没有可执行工具时，不需要外部准入 Effect。
- 外部操作发出前，从所选绑定解析恢复计划，不把这些计划加入可复用 Agent 或工具声明。工具共用同一执行流程。
- CompileFlow 保留原解析后的流程定义。源码语义变化产生新的定义摘要；托管发布可使用版本化 Process 引用。部署方负责保留原实现。
- 重试和核验沿用 CompileFlow 提供的原 Effect 标识（`effectId` 元数据）。正常工具结果及核验确认的结果使用同一输出校验，未决结果交给 CompileFlow 恢复。
- 同步应用适配器采用协作式截止时间，不能保证强制停止任意 Java 线程。

装配与可运行示例见 [Durable 集成指南](../../integrations/compileflow/longo-durable/README.zh.md)。

### 10.3 部署与步骤标识

Durable 分开保存部署绑定和当前步骤。

- `DurableAgentBindingIdentity` 包含 Harness 能力摘要、Agent 契约、已批准的模型和工具标识、对应契约与实现和恢复策略摘要，以及宿主计算的部署制品摘要。运行时版本号只用于诊断。
- `DurableAgentFrame` 保存绑定摘要、已提交的 `DurableStepEvidence`、可移植状态、请求和截止时间及当前操作状态。较大内容保存在不可变存储中。
- CompileFlow 保存紧凑的 `DurableAgentContinuation`，通过引用读取帧。外部观察、观察时间及后续续接均通过持久回执保留。

每次模型调用先准备步骤、组装能力、完成接纳检查，再派发请求。上下文、可见工具、所选模型和选项可以在批准的部署范围内变化。步骤记录提交后，恢复直接读取该记录，不重新发现可能变化的来源。Action 在派发前检查原绑定；如果历史实现或绑定不存在，停止执行，不能使用同名的新模型或工具代替。只有满足所需语义部署标识时，新运行时版本才可以恢复原任务。

详见 [DurableAgentBindingIdentity](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/binding/DurableAgentBindingIdentity.java)。

### 10.4 会话、审批与最终结果

CompileFlow 驱动 Durable 执行，保存原流程位置和操作记录。Longo 的会话与产品界面展示这些记录，但不另行恢复或派发同一次操作。通过受支持的产品或集成 API 发送控制命令，不直接修改流程状态。

Durable 工具接纳决定可以要求审批。`REQUIRE_APPROVAL` 绑定原调用并进入 CompileFlow Wait，由原一次性 WaitToken 解决。它不会保持外部策略调用开启等待用户响应。步骤装配本身属于 Effect，因此已经提交的步骤不会在恢复时重复调用外部能力。

最终回答先在本地校验，再通过 Effect 调用历史部署的最终接纳检查，保存决定并进行无外部 I/O 的归约。恢复核验原回执；结果未知时不再次调用 Gate。`CONTINUE` 保存候选回答及运行时反馈，再装配下一步；检查失败或没有返回结果时，不编造批准决定。

Durable 是预览能力，不属于默认 SDK 发布构建。使用前应验证实际配对的 PostgreSQL 崩溃和竞态场景、历史定义与部署保留、审批及重连行为，以及目标业务事务。详见 [Durable 一致性验证](../reference/DURABLE_CONFORMANCE.zh.md)。

## 11. 能力模块与产品

| 能力 | 实现模块 | 如何接入运行时 |
|---|---|---|
| 模型服务 | 各模型适配器 | 实现 `AgentModel`，转换终态 |
| 技能 | `longo-skills` | 提供有界上下文和工具 |
| Web 搜索 | `longo-web-search` | 提供工具，网络与凭据由宿主控制 |
| MCP | `longo-mcp` | 通过 `ToolProvider` 提供 Local READ 工具 |
| ACP | `longo-acp` | 将受支持协议操作映射到共同 Session API |
| 沙箱及命令 | Code 的具体执行后端 | 选择并验证具体命令执行机制 |
| Code | `longo-code` | 工作区工具及上下文 |
| Governance | `longo-governance` | 工具策略、步骤证明、审计 |
| Durable | CompileFlow 集成 | 持久执行及恢复 |
| 遥测 | OpenTelemetry 适配器 | 观察有上限的事件 |
| 身份与凭据 | 应用宿主 | 提供认证、授权及资源 |

产品可以是嵌入式 Java 应用、CLI、IDE、应用服务器或企业平台。宿主负责创建资源、选择配置及模型、定义使用界面与权限、管理运行时生命周期。应用不必实现一套通用 Product 框架。

## 12. 常见场景与处理方式

| 场景 | 处理方式 |
|---|---|
| 会话历史超过模型上下文 | 有界读取完整历史后缀，并检查最终请求预算 |
| 图像、文件、音频或资源输入 | 检查端到端适配契约，拒绝不支持或有损转换 |
| 新的模型结束原因 | 转换为 `UNKNOWN`，不派发工具或接纳最终回答 |
| 私有推理及续接数据 | 保留适配器需要的不透明数据，不把它当作授权 |
| 路径与网络权限 | 宿主及实际执行边界检查具体调用 |
| 持久审批 | 使用 Wait/Trigger，不阻塞内核线程等待用户 |
| 业务幂等及结果核验 | 使用明确的恢复契约和应用契约 |
| 并发写入会话 | 乐观版本检查并报告冲突 |
| 需要跨崩溃继续的后台任务 | 使用 Durable，而不只是保存对话 |
| 自由文本工具输入 | 校验支持的输入契约，不与消息内容混用 |
| 步骤执行中发现能力变化 | 保留当前绑定，新能力用于后续步骤 |
| 扩展配置无效 | 修改 builder 前完整校验 |
| Java 实现发生变化 | 创建新运行时版本 |
| 不可信或自动生成代码 | 使用明确选择并验证的隔离机制 |
| 部署变化后恢复 | 核对原流程、制品及执行绑定 |

## 13. 需要验证的故障行为

下表说明候选版本必须验证的行为，不代表某一次历史测试已经通过。

| 故障场景 | 要求 |
|---|---|
| 无法识别的模型结束原因 | 不派发工具，不接纳最终回答 |
| 输出达到上限并包含截断工具调用 | 不执行处理函数，记录对应失败 |
| 模型可能派发后抛出未分类异常 | `MODEL_OUTCOME_UNKNOWN` |
| 适配器确认模型调用失败 | `MODEL_FAILURE` |
| WRITE 可能派发后超时或取消 | 保留 `UNKNOWN` 并停止 |
| 输入或输出 schema 无效 | 分别在处理函数执行前、结果接纳前拒绝 |
| 多工具批次中途崩溃 | 保留已提交结果；根据已保存的计划，将可能已开始的组记录为未知，后续调用记录为未开始 |
| 工具意图提交后、结果提交前崩溃 | 使用原执行计划，不自动重放该组 |
| 业务写入已提交但响应丢失 | 保留未知结果，核验原操作 |
| 会话追加响应丢失 | 根据原标识及快照核实是否提交 |
| 历史截取位置落在工具批次中 | 保留完整的调用与结果结构 |
| 历史较长、请求预算较小 | 有界读取历史并生成有效请求 |
| 审批参数变化 | 重新检查具体新调用 |
| Durable 外部读取中断 | 不仅因只读就自动重放 |
| Durable 写入结果未知 | 使用原冻结的恢复策略 |
| 会话和 Durable 展示同时存在 | 只有一个执行宿主派发原操作 |

验证要求见[发布标准](../reference/RELEASE_CRITERIA.zh.md)，持久执行测试见 [Durable 一致性验证指南](../reference/DURABLE_CONFORMANCE.zh.md)。
