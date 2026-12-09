# Longo Durable 实现与证据

[English](DURABLE_CONFORMANCE.md) | 简体中文

> 状态：Developer Preview；使用真实 PostgreSQL 故障矩阵核验 Agent facade。产品入口受理、工作区逻辑占用与历史部署保留仍须分别闭合。

## 1. 执行协议

当前 Durable 执行协议携带原 Agent、Prompt、Model、Tool、Harness 装配及 `RunLimits` 绑定：

```text
Plain: durable-agent.tbbpm.xml
Managed: durable-agent-managed-v1.tbbpm.xml
  -> compact DurableAgentContinuation (runId, frameRef, route, recoveryPlan, interaction)
  -> retained DurableAgentFrame (schema 4, binding, budget, state and observations)
  -> historical deployment resolved by binding digest
```

普通流程同样适用于未启用 Context 或 Child 控制器的 Managed 会话。只有原会话配置启用了其中至少一个控制器，才选择三分支 Managed 流程；未启用的分支不会获得控制器的初始执行事实。两个内置流程使用 CompileFlow 的 Local definition 协议，启动时按定义摘要保存确切流程源码。普通启动读取 Classpath 定义，准备后的启动使用对应 Inline 定义。流程语义变化产生新定义摘要；只有发布到托管目录的流程才使用 Version/Alias。`processVersion=null` 表示没有托管目录版本，不决定 Agent 行为。

Plain 的 agentLoop，以及 Managed 的 agentLoop、contextLoop、childLoop，均设置 `maxIterations=262144`。它们限制流程路由次数，不等于模型或工具调用次数。`RunLimits` 的模型轮次硬上限为 4,096，工具调用硬上限为 65,536；具体调用还受更小预算限制。

恢复使用 CompileFlow 保存的流程位置及续接状态，Longo 通过 Frame 中的绑定摘要解析原部署。源码见[普通流程](../../integrations/compileflow/longo-durable/src/main/resources/META-INF/longo/processes/durable-agent.tbbpm.xml)和 [Managed 流程](../../integrations/compileflow/longo-durable/src/main/resources/META-INF/longo/processes/durable-agent-managed-v1.tbbpm.xml)。

## 2. 唯一执行路径

```text
agentLoop (maxIterations=262144, until route == DONE)
  -> projectSession (Effect, bounded retry)
  -> recovery (replayable: read continuation.recoveryPlan)
  -> route
     STEP         -> materialize (Effect)
     PROVIDER     -> provider (Effect)
     ADMISSION    -> admission (Effect)
     APPROVAL     -> toolApproval (Wait) -> applyApproval (Effect)
     QUESTION     -> userQuestion (Wait) -> applyQuestion (Effect)
     TOOL         -> tool (Effect)
     FINALIZATION -> finalization (Effect)
  -> next iteration
DONE -> finish (Effect, bounded retry)
```

上图是 Plain 主流程的路由图，省略等待前的变量清理和期限准备。Managed 还包括按能力启用的 Context、Child 控制器及专用 Child 收集路径。模型、工具、准入和最终决定的状态归约位于 `DurableAgentProcessActions` 内，而不是每个纯计算都对应一个 XML Action。Local 和 Durable 共用 `AgentCausalReducer`；Harness 创建不可变步骤快照，准入只接受或拒绝原快照。

## 3. Effect 的恢复职责

模型和工具绑定包含 CompileFlow `EffectRecoveryPlan`。下一次操作的计划随续接状态保存，由流程的 recovery Action 读取，原生 Effect 通过 `recoveryPlanVariable` 固定它。恢复使用已保存计划，不根据当前配置重新决定。

默认绑定为 MANUAL，但 Longo 会将这种计划转换为仅核验已保存回执的恢复计划。装配、准入及最终决定也使用回执核验：最多 3 次核验、100 毫秒间隔、30 秒恢复期限。找到原结果时继续归约；没有足够证据时保持未知，不因此重发外部调用。显式 RETRY/RECONCILE 绑定才允许按应用定义的恢复策略处理外部操作。RECONCILE 绑定需要相应核验器。

参见 [DurableAgentProcessActions](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/runtime/DurableAgentProcessActions.java)。

## 4. 历史部署绑定

`DurableAgentDeploymentSource` 只按强类型 `DurableAgentBindingDigest` 解析历史 semantic capability
deployment。Binding digest 包含 Agent contract、Harness semantic capability digest、exact Model/Tool
contract、implementation identity 与 recovery contract、Host policy implementation/configuration digest，以及
Host 提供的 application deployment artifact digest；JVM runtime generation 仅是诊断 provenance。后续
generation 只有在仍能解析同一 semantic binding 与同一 application artifact 时才能恢复历史 Run，不能用
同名 gate/provider 替换。

当前授权、凭据、sandbox permission 仍在每次真实 dispatch 的执行边界重新检查；历史 Snapshot
不是授权票据。

## 5. 产品 API

- `DurableAgentProcessActions` 以固定 bean 名 `compileflowDurableAgentActions` 接入内置流程，Host 负责装配；
- `DurableAgentService`：分配一个 UUID scalar，同时作为 `RunId` 与 `ProcessRunId`；
- `DurableAgentResult`：明确区分 Agent terminal、Process infrastructure failure、cancel、active 与 not-found。

Start 直接把 bundled explicit `ProcessDefinition` 交给 `DurableProcessService`；Process 注册、精确绑定与
Run admission 属于同一个 mutation，不存在拆分的前置注册协议。

调用方可预分配 `RunId`。Start 响应不确定时用同一个 ID 查询，绝不分配第二个逻辑 Run；它是 occurrence
identity/recovery handle，不是通用业务幂等键。

`prepare` 生成可持久保存的 `DurableAgentPreparedStart`，冻结首次受理时间、deadline、历史 binding、
应用工件摘要、内置流程源码摘要与完整初始证据引用；`start(prepared)` 不重新选择预算起点。
准备期间不会创建 Process 或调用外部能力。Product 必须先原子保存受理身份与该值，并将未启动的
初始证据列为保留根。Run 查询为空不能区分未创建与已被清理；只有产品证明存储世代和保留窗口未变，
才能继续同一启动。应用工件校验仅保护冻结启动，不替代已有 Run 的 worker 版本部署与历史能力解析。

最终接纳 Gate 本身不保存在 Frame 中。`reduceProvider` 固定通过本地校验的候选回答；`finalization` 调用历史部署中的 Gate，保存原决定，再由 `reduceFinalization` 应用 ACCEPT、CONTINUE 或 REJECT。恢复通过 `reconcileFinalization` 读取原回执，不重新调用 Gate。缺少决定时不能假定通过。CONTINUE 保存候选回答和运行时反馈后进入下一步。

成功的 `completesRun` Tool 是另一种已存在的显式完成合同：先校验该 Tool 自身的输出，再归约 STOP
或成功完成；补齐同批后续 skipped 结果并提交稳定身份的最终消息，不再调用 Provider，也不进入模型
FinalizationGate 或 Agent 输出 schema。Local 与 Durable 共用纯结果分类；多模态 STOP 保存原工具结果，
终态诊断使用有界非空摘要。非纯文本完成输出形成确定的工具失败，避免在消息提交前抛出转换异常。

Tool policy gate 是闭合三态：`ACCEPT / REJECT / REQUIRE_APPROVAL`。前两者在 bounded Effect 中提交；第三种
只冻结 exact 工具调用、policy、reason 与 deadline，然后进入 bundled Process 的 `toolApproval` Wait。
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
