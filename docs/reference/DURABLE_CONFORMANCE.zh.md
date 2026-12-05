# Longo Durable 实现与证据

> 更新：2026-10-20
> 状态：Developer Preview；使用真实 PostgreSQL 故障矩阵核验 Agent facade。产品入口受理、工作区逻辑占用与历史部署保留仍须分别闭合。

## 1. 当前终态

Agent 不再按请求生成 Process Definition。所有 Agent、Prompt、Model、Tool、Harness composition 与
`RunLimits` 共用一份稳定协议：

```text
ProcessDefinition.Classpath
  = durable-agent
  @ META-INF/longo/processes/durable-agent.tbbpm.xml
PreparedStart
  = same bundled source, pinned as ProcessDefinition.Inline

Run input
  = compact continuation referencing content-addressed evidence
Evidence
  = bindingDigest + immutable RunLimits/deadline + portable Agent causal state

Step
  = dynamic composition before admission
  -> one immutable HarnessStepSnapshot

Tool occurrence
  = one generic Effect
  + occurrence-frozen EffectRecoveryPlan
```

该内置流程走 CompileFlow Local definition 协议：Start 原子解析 classpath source，并按 definition digest
注册 exact stored Process；源码语义变化会自然形成新的 durable process identity，不伪造
`ProcessRef.Version`。只有独立发布到 managed catalog 的流程才使用 Version/Alias。Prompt、Tool inventory、
Model、limits 与当前 JVM publication 不构成 Process definition identity。

最新 Durable strict profile 要求 `while` 在 Process source 中可静态证明有界：外层 Agent loop 的
`maxIterations=4096`、批内 Tool loop 的 `maxIterations=65536` 与公开 `RunLimits` 的全局硬上限一致；
Tool admission loop 的 `maxIterations=131072` 覆盖每个 Tool 最多一次 policy Effect 加一次 approval Wait resume。
每次调用更小的限制仍由持久 reducer 执行，结构上限不替代 invocation budget。

CompileFlow 的 Local definition Run 在通用 `ProcessRunView` 中以 `processVersion=null` 表示“没有 managed
catalog 版本归因”。Agent 不读取该字段决定任何语义：普通 Start 解析 classpath，冻结启动校验后提交同一内置源码，
恢复权威是 CompileFlow 已提交的 `processId`/continuation，应用执行权威是 Frame 中的 binding digest。

## 2. 唯一执行路径

```text
prepareStep (replayable)
  -> materializeStep (Effect/manual)
  -> admitStep (replayable)
  -> resolveProviderRecoveryPlan (replayable)
  -> providerTurn (Effect/occurrence-frozen plan)
  -> AgentCausalReducer
     -> final candidate
        -> finalizationEffect (Effect/manual)
        -> reduceFinalization (replayable)
           -> ACCEPT / CONTINUE / REJECT
     -> prepareToolBatch (replayable; no Host gate means no Effect)
        -> toolAdmissionLoop (bounded)
           -> admitToolBatch (one Effect/manual per executable call)
           -> REQUIRE_APPROVAL
              -> toolApproval (CompileFlow Wait; no Effect lease)
              -> applyToolApproval (replayable typed completion)
     -> prepareTool
        -> resolveRecoveryPlan (replayable)
        -> executeTool (one generic Effect)
        -> acceptTool
           -> ordinary continuation / STOP / explicit Tool completion
  -> next Step
```

Local 与 Durable 共享 `AgentCausalReducer`。Harness 先在一个 package-private `StepDraft` 中完成 Context、
Tool exposure、projection、Model selection 与 options，随后只构造一次 immutable
`HarnessStepSnapshot`；Admission 只能接受或拒绝这个 exact snapshot，不能重写它。

## 3. Effect recovery ownership

Agent 不定义第二套 recovery policy。`DurableModelBinding` 与 `DurableToolBinding` 都直接持有 CompileFlow
`EffectRecoveryPlan`。稳定 Process 在 Provider/Tool occurrence 签发前把 exact binding 的闭合 plan 写入
Process 状态，generic Effect 的 `recoveryPlanVariable` 读取该值；CompileFlow 随 occurrence 一并提交并持久化。
Worker 只执行 Store claim 中的 frozen plan，不重新询问当前 deployment。默认 binding 都是 `MANUAL`；
只有显式提供稳定 idempotency adapter 或 reconcile proof adapter 才能选择 `RETRY/RECONCILE`。

Provider 与 Tool 各只有一个静态 `reconcileAction` capability。若当前 plan 选择 `RECONCILE` 但 binding
没有 reconciler，deployment 构造即失败关闭。

## 4. 历史 deployment binding

`DurableAgentDeploymentSource` 只按强类型 `DurableAgentBindingDigest` 解析历史 semantic capability
deployment。Binding digest 包含 Agent contract、Harness semantic capability digest、exact Model/Tool
contract、implementation identity 与 recovery contract、Host policy implementation/configuration digest，以及
Host 提供的 application deployment artifact digest；JVM runtime generation 仅是诊断 provenance。后续
generation 只有在仍能解析同一 semantic binding 与同一 application artifact 时才能恢复历史 Run，不能用
同名 gate/provider 替换。

当前 authorization、credential、sandbox permission 仍在每次真实 dispatch 的执行边界重新检查；历史 Snapshot
不是授权票据。

## 5. 产品 API

- `DurableAgentActionBridge(source)`：以固定 bean 名 `compileflowDurableAgentActions` 服务 bundled Process；
- `DurableAgentService`：分配一个 UUID scalar，同时作为 `RunId` 与 `ProcessRunId`；
- `DurableAgentResult`：明确区分 Agent terminal、Process infrastructure failure、cancel、active 与 not-found。

Start 直接把 bundled explicit `ProcessDefinition` 交给最新 `DurableProcessService`；Process 注册、精确绑定与
Run admission 属于同一个 mutation，不存在拆分的前置注册协议。

调用方可预分配 `RunId`。Start 响应不确定时用同一个 ID 查询，绝不分配第二个逻辑 Run；它是 occurrence
identity/recovery handle，不是通用业务幂等键。

`prepare` 生成可持久保存的 `DurableAgentPreparedStart`，冻结首次受理时间、deadline、历史 binding、
应用工件摘要、内置流程源码摘要与完整初始证据引用；`start(prepared)` 不重新选择预算起点。
准备期间不会创建 Process 或调用外部能力。Product 必须先原子保存受理身份与该值，并将未启动的
初始证据列为保留根。Run 查询为空不能区分未创建与已被清理；只有产品证明存储世代和保留窗口未变，
才能继续同一启动。应用工件校验仅保护冻结启动，不替代已有 Run 的 worker 版本部署与历史能力解析。

Finalization gate 本身不进入 Frame。`reduceProvider` 只冻结已经通过本地 schema/state 校验的 candidate；
`finalizationEffect` 调用历史 deployment 中的 gate，并只持久化闭合 decision；
`reduceFinalization` 无 I/O 地确定性应用 `ACCEPT/CONTINUE/REJECT`。失败或超时不会伪造 decision，
`CONTINUE` 会提交 candidate 与 Runtime-owned feedback 后回到干净的下一 Step。

成功的 `completesRun` Tool 是另一种已存在的显式完成合同：先校验该 Tool 自身的输出，再归约 STOP
或成功完成；补齐同批后续 skipped 结果并提交稳定身份的最终消息，不再调用 Provider，也不进入模型
FinalizationGate 或 Agent 输出 schema。Local 与 Durable 共用纯结果分类；多模态 STOP 保存原工具结果，
终态诊断使用有界非空摘要。非纯文本完成输出形成确定的工具失败，避免在消息提交前抛出转换异常。

Tool policy gate 是闭合三态：`ACCEPT / REJECT / REQUIRE_APPROVAL`。前两者在 bounded Effect 中提交；第三种
只冻结 exact Tool call、policy、reason 与 deadline，然后进入 bundled Process 的 `toolApproval` Wait。
`DurableAgentWaitDescriptionProvider` 将该冻结请求作为 `WAIT_COMMITTED` attributes 发往受认证 Outbox；
Product 必须保护 raw `WaitToken`，外部 UI 只持有自己的 interaction id。`DurableAgentService.completeApproval`
用一次性 token 提交 `APPROVED / REJECTED / EXPIRED` 与 actor/reason；批准前不签发 Tool Effect，拒绝或过期
则 fail closed。Host 将 `DurableAgentWaitDescriptionProvider` 注册为 CompileFlow 的
`DurableWaitDescriptionProvider`；若应用还有其他 Wait provider，使用其 fallback 构造器组合，不能建立第二套
Wait registry。普通 Local `ToolAdmissionGate` 只能适配为 ACCEPT/REJECT，不会在 Effect 中等待人。

## 6. 真实数据库与故障验收

使用独立测试 PostgreSQL 实例，并在与当前 CF 源码配对的 Maven 仓库中构建。数据库环境变量及各自独立的
数据库要求以 CI 配置和 release 校验脚本为准。不要指向生产数据库。

```bash
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am test
```

单独执行证据故障矩阵：

```bash
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=DurableAgentEvidenceFaultConformanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

该矩阵要求显式配置 `LONGO_DURABLE_TEST_URL`，以及具备创建测试数据库权限的测试角色。
矩阵先迁移一个不执行任务的专用模板库，每个参数化用例从该模板创建独立数据库。子 JVM、原 Host 与恢复 Host 使用同一数据库；不同用例不共享 CF Claim
空间。正常清理在 Worker 已确认退出并保留测试证据之后删除本用例创建的数据库，不强制断开仍活跃的连接。
测试实例必须独立，不能借用生产集群。固定的 150 ms 停止预算仅用于验证故意阻塞的 Worker；其他测试
使用 Runtime 的正常关闭配置。

证据故障矩阵包含 36 项，其中包括单独验证故障注入点确实发生在 COMMIT 之后的测试，并覆盖 COMPILED 与 INTERPRETED 两种执行模式：
外部成功与 raw/result 回执之间的进程退出、提交确认丢失、回执缺失/损坏及原始内容恢复、原租约失效、
确定未执行后的有限重试、暂时无法观察的 UNKNOWN、以及 Worker 停止时保留原始执行事实。

完整验收还包括 Agent facade、交互期限、工具结果、冻结启动、Session、接纳事务、产品与业务恢复等契约。
`scripts/verify-durable-conformance.py` 逐个校验必需测试方法和参数实例、报告新鲜度、
零失败/错误/跳过以及配对的 CF 制品身份。仅有矩阵定义、旧日志或静态扫描不能证明当前候选通过。

## 7. 证明范围

这些测试证明相应的原始事实及交错，不等同于穷举所有 lease loss、网络分区和 reconcile race。
实际产品接入仍需验证部署注册、执行域隔离、证据保留、容量、运维与恢复。新的结论必须对应实际
测试报告、源码及制品，而不是用更多 Kernel 状态、表或通用 registry 代替验收。
