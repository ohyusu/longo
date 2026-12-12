# Longo Harness 契约

[English](HARNESS_CONTRACT.md) | 简体中文

> 状态：规范性
> 架构来源：[Longo 架构](LONGO_ARCHITECTURE.zh.md)

## 使命

Harness 在精简、职责明确的内核之外，组合类型明确的能力并管理会话，形成原生 Agent 运行时。

核心调用链为 Product -> Harness -> Causal Kernel。Capability 模块通过 Harness 的类型化接口提供具体实现。Governance 独立负责授权，Durable 独立负责恢复。Profile、Native Extension delivery、composition 和 Typed Extension Fabric 分别对应清单、制品交付、组合操作和设计原则，不是新增的运行时层。

Harness 负责具体能力的契约，以及为每个 Step 确定可执行内容。它不是插件容器、服务注册表、依赖注入运行时或字节码加载器。Governance 负责策略决策；CompileFlow Durable 负责自动崩溃恢复；Product Host 负责依赖解析、Profile、部署代次、用户体验和信任决策，也负责其显式构造的应用资源，除非 API 明确转移资源所有权。

Kernel **不得**依赖 Harness 或 Extension-delivery 类型。Harness **不得**依赖原生 Extension delivery 模块。

职责分配原则：Product 选择；Harness 组合；Kernel 保证；Capability 实现；Governance 授权；Durable 恢复。

## Harness 所有的不变量

Harness **必须**拥有：

1. 会话标识、规范对话记录、基于预期版本的乐观追加，以及有上限的历史读取与构建；
2. 区分受存储容量限制的会话历史与独立受限的模型请求；
3. 将补充上下文构建为 `CONTEXT`，而不是隐式赋予它 `SYSTEM` 消息的权威；
4. 具体类型化能力契约、领域特有组合规则、scope 与 Step 可见性；
5. 每次 Provider 请求前一个不可变 `HarnessStepSnapshot`；
6. 在对应工具批次中保持精确的 schema 与执行处理器绑定；
7. Kernel 之上的 model/tool run control、inbox、steer 和 follow-up 组合；
8. 在任何工具派发前，持久保存模型提出的 ToolCall 意图；
9. 按顺序持久保存结算记录，并修复中断后尚未闭合的会话记录；
10. 会话追加结果不确定或能力组合冲突时，拒绝继续执行。

`SessionStore.page` 按固定快照分页，每页 1–100,000 条。`append` 核对预期版本，原子追加连续记录，返回有大小限制的 `SessionCommit`（新 head、原版本及追加条数），而不是完整历史。同一会话内消息 ID 重复时，整个追加操作以 `session.duplicate-message-id` 拒绝，即使内容完全相同；不同会话之间允许保留同一个消息标识。空批次仍检查预期版本，但不会创建新的事实。容量耗尽时拒绝追加，不悄悄淘汰历史。文件与 PostgreSQL 存储每个会话最多保留 64 MiB、100,000 条记录。`InMemorySessionStore` 的默认总容量为 1,024 个会话、100,000 条记录以及 67,108,864 个近似载荷计量单位，由所有会话共享。计量包含 UTF-16 代码单元和嵌入资源的原始字节，并不是实际堆内存用量或序列化字节数。这些是存储限制，不是模型输入预算。

中断的调用**不得**自动重放。重新打开会话时，Harness 根据已保存的 `ToolDispatchPlan` 补齐未完成批次的结算记录。如果首个未结算调用属于允许派发的组，则该组内尚未结算的调用记为 `TOOL_OUTCOME_UNKNOWN`，后续调用记为 `TOOL_NOT_STARTED`。如果该调用不允许派发，则剩余调用全部记为 `TOOL_NOT_STARTED`。执行计划缺失或无效时拒绝恢复。修复完成后停止，不调用模型或工具。如果远端操作标识已知，可以通过协议适配器查询或重新订阅；初次发送结果未知时不得盲目重发。

## Typed Extension Fabric 原则

内核正确性约束之外的功能**应当**通过稳定、具体、类型明确的扩展接口实现。"Fabric" 是设计原则，而非通用插件接口。

每个 Step 扩展点**必须**声明明确的操作语义及组合规则：

1. **PROVIDE**：提供由自身负责且有上限的事实、参数或精确绑定；
2. **SELECT**：从宿主批准的完整候选集合中选择一个精确绑定；
3. **PROJECT**：遵守指定约束（包括只允许收窄范围），生成消费者可见的视图；
4. **DECIDE**：由指定的决策方在一个因果边界作出决定；
5. **OBSERVE**：观察已经提交的不可变事实，但不能改变执行。

这些 Typed Step Fabric 动词是语义，不是通用基类型或五个 Runtime 层。公共 API 采用 `ToolProvider`、`ContextContributor`、`ToolExposurePolicy`、`HarnessStepAdmissionGate` 等名称，不使用 `Capability<Object, Object>` 或 `PluginContext`。真正的领域 decorator 仅在命名明确、类型化、具有显式权威和确定顺序的契约中成立，不能据此引入通用 wrapper 或 middleware 角色。

内置与外部实现**必须**使用同一类型化能力契约。Harness 业务代码**不得**按 contribution 来自内置 Java、Maven artifact、Spring、Skill、MCP 或 A2A 分支处理。ACP 是 Product 互操作边缘，不将自己投影为 Harness source。

类型化 Java seam 定义生产边界，并不要求可信 adapter 背后的源 artifact 必须是 Java。声明式 package 和远端/协议结果在通过各自身份、权威及校验规则后，可以通过该 seam 物化。Harness **不得**将这些区别抹平为通用 Plugin 或 artifact executor。

## 最小受支持能力扩展点

以下类型化接口定义受支持的组合边界及成熟度：

- `ContextContributor`：有界暂态 Context；
- `ContextProjector`：可信、高权威且保持原权威的模型 Context view；远端或不可信 adapter 默认不获得该 seam；
- `ToolProvider`：动态精确可执行 Tool；
- `ToolExposurePolicy`：Developer Preview、对完整 Tool 声明全集 fail-closed 单调 PROJECT；
- Session store/materialization 契约；
- 完全冻结边界上的一个不可改写 Step admission gate。

Agent 静态 Tool **必须**先经过 Harness 自有的第一方 `ToolProvider` 投影，采用与外部或 bundled provider 相同的物化、上限、冲突、身份和 snapshot 规则。每次 Provider 请求获得新的不可变 Step snapshot。实时 Skill、MCP、policy 或配置变化只影响下一 Step。

有序 `ContextProjector` 可减少或重排普通模型 Context，但**不得**添加、删除或替换规范开头 `SYSTEM` 消息，或将 `SYSTEM` 放在其他位置。即使没有注册 projector，Harness 也重新校验每个投影 transcript 和最终有效 conversation。可选 provider problem 可能被摘要并作为 Durable evidence 持久化，因此其公共消息只包含有界异常类型摘要，永不包含 provider 异常消息。

每个 `ToolExposurePolicy` 在 Tool provider 结算后接收相同、完整、不可变的 `ToolSpec` 全集。Policy 只通过集合交集组合，不能新增、改写、重命名、重排、包装或调用 Tool。保留的声明维持精确 `ResolvedTool` binding 和源顺序。隐藏 Tool 不出现在 Provider 请求和 Step 可执行集合中。Policy 失败或输出全集外名称使 Step fail closed。渐进发现可以为下一 Step 预热有界 Session-local selection，但**不得**通过桥接名派发当前隐藏 Tool。

Resource、Prompt 和 Agent-delegation 签名在独立 adapter 证明相同契约前**必须**保持不支持。执行基础设施所有权固定在 Harness capability 领域，但在独立消费者证明共享 filesystem/process/workspace 不变量前，不冻结通用 `ExecutionEnvironment` 或 `Sandbox` API。

## Harness Extension delivery 原则

`HarnessExtension` 是 Extension package 不可变的 Harness 面，包含：

- 作者声明的逻辑 id 和 version；
- 有序具体类型化 capability 对象；
- 独立由 Host 解析的不可变 artifact digest 和 source。

它不是 capability、service superclass 或运行时 context。其 0.1 接口面**不得**暴露 install/activation callback、依赖查找、registry、event bus、reload、unload 或 sandbox 声明。

Host 保留向 Harness builder 或 `HarnessExtension.Builder` 提供对象的所有权。关闭 Harness **必须**保持 Host 共享的 model、MCP、sandbox、browser 和 remote Agent client 开放。Extension 仅获得其类型化契约授予的生命周期权威。

Harness **不得**暴露 `ContributionType<T>`、通用 plugin context、service locator 或 plugin-defined authority registry。Package 与 Product 代码不能增加 Harness 或 Kernel 权威点。

Host 解析的 artifact 证据优先于 provider 自我声明。Extension metadata 不能自行赋予信任；Governance 和 Product policy 拥有信任。无效 extension profile **必须**在部分修改 Harness builder 前失败。

## 权威原则

不同权威需要不同类型化 seam：

- Context 是 Host 注入的暂态信息。
- Tool 是模型调用、受 Host policy 约束的可执行行为。
- Resource 是可发现/可读取的数据，不自动对模型可见。
- Prompt 是显式激活/渲染的指令或 workflow 内容。
- Remote Agent 是异步委派生命周期，本质上不一定是 Tool。
- Execution substrate 是 Host/Governance 选择的基础设施，而非模型可见权威。

Harness **不得**暴露 `on(String, Object)`、Object payload、通用 waterfall、任意 middleware、字符串 key 查找或 `Map<Class<?>, Object>`。Extension 代码不能通过普通 hook 绕过 Kernel 校验或 Governance。

## Scope 与生命周期原则

Runtime、Session、Step 和 Invocation scope 是一等领域语义。相关类型化契约决定 capability 何时物化。禁止全局可变 Extension singleton 或 locator。

Product Host 拥有原生应用生命周期和 Runtime Generation。动态协议 capability 可通过类型化 provider 在 Step 边界刷新。0.1 Harness 不拥有通用 activation graph、registration scope、graph lease 或 unload lifecycle。

不可信 capability 经可信 adapter 通过 MCP、A2A、进程隔离或其他显式协议进入。ClassLoader、JPMS 或 PF4J 的隔离边界**不得**被描述为安全沙箱。

## Runtime 与 Step 身份原则

每个 `HarnessStepSnapshot` **必须**携带：

1. `HarnessRuntimeIdentity`：精确 Host 创建的 JVM/deployment generation 与领域规范 native provider/policy 身份，包括精确 Step-admission 语义；
2. 确定性 Step digest：来自唯一规范冻结 Provider 请求证据投影，加上动态 Context provenance、精确可执行 Tool binding、所选 Model binding 和物化 problem。类型化 `ToolResultFact` 与 Provider continuation 事实属于请求证据，**不得**被第二份手工维护的 conversation projection 遗漏。

`Agent.metadata` 保存非语义应用注解，不授予权威，也不参与规范 Agent contract digest。Tool 声明不暴露开放 metadata：当前没有 Provider adapter 提供端到端语义投影。未来 Provider 特有功能必须演进为类型化 capabilities/options，并进入规范请求证据。Workspace-root 身份属于 Product/application execution context，永远不属于 Agent 注解。

原生代码或依赖发生变化时，创建新的 Runtime Generation。动态能力值只改变下一次 Step 快照。原则是**动态组合能力，而不是热替换字节码**。

Provider id/revision 标识可执行语义，而非仅配置标签。若原生 handler 行为发生变化，却没有相应动态值表示在 Step snapshot 中，provider revision 或 Host Runtime Generation **必须**变化。Harness 有意不对 Java handler 对象或字节码做 hash。

Durable 执行可以记录 runtime、contract、provider、artifact、binding、configuration 和 execution-world 身份。身份记录不授予 replay 权威。历史 binding 不可用或不兼容时恢复 fail closed，而不是替换为当前同名 provider。

## 内容投影冻结原则

Harness 物化生产有序 `MessageContent` 代数和更窄的 `ToolResultPayload` 代数。它们是不同的权威边界，都不是通用 content hierarchy。

任何晋级的内容契约**必须**保留有序 content identity、明确 role/authority、有界物化和精确 Step digest 输入。Resource 解析、授权、获取、过期与清理属于显式 Harness capability 或 Product/adapter owner；Kernel 消息解析**不得**进行隐藏 I/O。

Provider adapter **必须**拒绝不支持或有损投影，而不是静默丢弃、重排、字符串化或解引用内容。Harness **不得**暴露通用 `ContentPart`、Provider SDK union、仅 MIME 的权威或任意 map。内容变更必须在 codec 和 provider adapter 间保留顺序、身份、授权、上限及无损投影。

## Runtime 身份与资源生命周期

活动 Step 保留精确可执行 binding。动态 contribution 只影响下一次物化。原生实现变化需要新构造 runtime。Host 拥有资源生命周期与 deployment identity。

HarnessRuntimeIdentity 和 Step digest 描述组合与 Step 事实，而非完整部署。Durable 执行需要原可执行 binding，恢复时不得替换不同实现。

Skill resource 不授予执行权威。进程内 Java capability 是可信对象；不可信可执行程序需要隔离边界。

## 协议与模块原则

Harness Core **不得**依赖 Skill、MCP、ACP、A2A、Docker、browser、LSP、Code、Extension delivery、Governance、Durable 或 Product 实现。协议/backend 名词**不得**泄漏到公共 capability 契约。

Skills、MCP 和 A2A 通过 capability adapter 投影各自独特原语，不与 Typed Extension Fabric 竞争或成为其本身。ACP 将编辑器/客户端协议适配到公共 Product/Runtime 接口。外部 Agent 仍是 A2A delegation capability，**不得**替换 Native Agent 执行路径 `Product -> Harness -> Core`。

## Profile 原则

Product 管理已解析的配置，包括原生制品、协议来源、模型服务及配置引用。配置不属于内核领域对象，也不是可执行插件；不要求存在名为 `AgentProfile` 的公共类型。

0.1 Host 消费已解析 Profile。通用依赖求解器、bundle patch language、marketplace、自动 package 安装与 JVM 内热加载器推迟到独立 Product 证据证明必要之后。

## 准入规则

概念只有同时满足以下条件才可进入 Harness Core：

1. **运行时全局**：协调 Session/Step 或多个 capability。
2. **协议无关**：不泄漏具体协议/backend 名词。
3. **权威稳定**：控制语义在未来五年保持稳定。
4. **去重**：否则独立 capability/product 将重复实现同一语义。

一个实现保留在 module 内。两个独立实现可能证明第一方协作 seam 的必要性；冻结受支持 seam 前需要第三个异构实现或稳定外部权威边界。

独立权威、所有权或变化节奏是两个关注点不应强行放入同一 seam 的证据，但不足以证明应发布新 seam。上述运行时全局、协议无关、权威稳定及去重测试仍适用。

## 兼容性原则

Kernel API 为 Compatibility Ring 0。Harness 具体能力契约为 Ring 1，独立版本化。Extension package delivery 和 capability adapter 为 Ring 2。Product loader、manifest 与 deployment machinery 在单独晋级前为 Ring 3。

变更 capability 语义契约要求改变契约版本；Extension 版本字符串不能隐藏不兼容性。这些不变量变更要求对应更新契约与回归测试。
