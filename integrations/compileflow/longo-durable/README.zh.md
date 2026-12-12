# Durable Agent

[English](README.md) | 简体中文

Longo 通过 CompileFlow 的 `DurableProcessEngine` 执行持久化 Agent 流程。需要跨进程重启继续工作、等待审批，或恢复结果未知的外部操作时，可以选择此集成。嵌入式 Local Agent 不依赖 PostgreSQL 或 CompileFlow。

如果应用需要会话、请求回执及恢复能力，先参照 [Managed 应用示例](../../../examples/managed-application-standalone/README.zh.md)和[同 PostgreSQL 模式](SAME_POSTGRESQL_PROFILE.zh.md)。没有会话服务的嵌入式流程集成，可以使用下文的底层 Host。

## 权威边界

| 组件 | 职责 |
|---|---|
| CompileFlow Durable | 保存 Run、执行位置、Effect、Wait、租约、重试、核验及运维决定 |
| Longo | 选择原部署绑定，校验模型与工具观察，归约 Agent 状态并生成结果 |
| Evidence Store | 按摘要保存不可变正文和回执 |
| Inbox | 加密保留 Outbox 事件与 Wait 凭据，投递决定并更新展示状态 |

Process 只传递小型续接数据，不携带完整模型对话。外部观察先保存原回执及观察时间，再计算并保存后续状态。缺少回执不等于外部操作没有发生。

业务超时后，未知结果仍然未知。核验使用独立的 30 秒 I/O 截止时间，不延长原业务操作的截止时间。普通 shell 命令不会因为持有 Durable 租约就可以安全重试。

## 模型暂态进度

通过模型绑定的 `withProgress` 连接 `DurableModelProgressDelivery`，即可展示实时生成进度。预览沿用原 Run/Turn/Effect 标识，但不进入持久执行和恢复。消费者缓慢或断开不改变模型结果。详见[模型进度预览](TRANSIENT_MODEL_PROGRESS.zh.md)。

## 异步业务操作

普通 `DurableToolExecutor` 返回终态结果。其核验器负责 Effect 故障恢复，不用于正常等待中的业务任务。

耗时业务可以使用 CompileFlow 的 Effect → Wait → Effect。[独立异步业务示例](../../../examples/durable-async-operation-standalone/README.zh.md)使用类型明确的请求及回执、真实 PostgreSQL 和跨 JVM 恢复，并通过受控业务账本验证截止时间。它不会让任意 Agent 工具自动挂起，也不验证真实第三方 SaaS 行为。详见[异步业务操作](ASYNC_BUSINESS_OPERATIONS.zh.md)。

## 固定流程与可选 controller

Longo 提供两个流程定义。准备、注册、发布和恢复都使用同一原定义摘要。

| 流程 | 启用能力 | 启动输入 |
|---|---|---|
| Plain（`durable-agent`） | 不启用 Context 或 Child | 前台执行的续接状态 |
| Managed（`durable-agent-managed-v1`） | Context、Child 或两者 | 前台续接状态、固定的控制器截止时间，以及每个已启用分支的续接状态 |

`managedBranches.enabledMask` 的 1、2、3 分别选择 Context、Child 和两者。全部关闭时使用 Plain。未启用的分支没有来源标识或证据根，也不需要相应控制器。仅启用 Context 时，普通工具不准备 Child 收集或保存空的 Child 回执；启用 Child 时遵循原收集协议。

Context 等待沿用原 load Effect 标识及截止时间。Managed 准备会保存同一 Session 的前台及已启用分支的初始根，其来源从 Run、前台 Frame 和控制器截止时间派生。恢复前检查完整 LOAD Frame、原请求时长及可选绝对截止时间。普通请求仍使用 Plain 准备，应用不需要实现额外控制器框架。

## 装配

需要会话、持久请求幂等、历史和通知时，优先使用 `PostgresDurableAgentApplication`（[装配指南](SAME_POSTGRESQL_PROFILE.zh.md)）。它在受理事务内创建原生 CompileFlow Run，由 CompileFlow 发现并推进已提交的任务。

以下底层 `DurableAgentHost` 适合没有会话或已有独立业务受理机制的应用。先使用 JDK 21 [构建配套的 CompileFlow 依赖](../README.zh.md)。应用提供 PostgreSQL JDBC、连接池、`compileflow-durable-postgresql`、能够解析原部署的 `DurableAgentDeploymentSource` 和持久 AES 密钥。使用受保护的配置或 KMS 管理密钥，不要每次启动重新生成。

构造 Host 前安装以下 classpath 迁移，分别使用独立的迁移历史：

- `db/compileflow-durable/postgres/migration`：CompileFlow 内核。
- `db/longo/durable`：Longo 正文、回执及加密 Inbox。

以下变量由应用提供，示例不包含默认凭据。

```java
var evidence = new PostgresDurableEvidenceStore(dataSource, domain, 5);
var inbox = new PostgresDurableAgentInbox(dataSource, domain, persistentAesKey);
var host = new DurableAgentHost(
        new PostgresDurableStore(dataSource), evidence, deployments, inbox, inbox,
        Clock.systemUTC(), configuration -> {}, DurableAgentPublication.NONE);
host.start();

RunId runId = RunId.of(UUID.randomUUID().toString());
host.agents().start(runId, deployment, request);
```

底层 Host 显式选择发布方式。`DurableAgentPublication.NONE` 不发布 Session 前缀；需要投影已接纳执行记录的 PostgreSQL 应用使用 ACCEPTED_PREFIX。

调用 start 前，先持久保存原 `runId`。响应丢失时，读取 `host.agents().getRun(runId)`。该 ID 标识原执行，并不是可反复使用的业务幂等键。

如果应用先提交受理事务、再创建 Process Run，可以持久保存准备后的启动数据，覆盖两步之间的故障窗口：

```java
var host = new DurableAgentHost(
        new PostgresDurableStore(dataSource), evidence, deployments, inbox, inbox,
        Clock.systemUTC(), configuration -> {}, applicationArtifactSha256,
        DurableAgentPublication.NONE);
var prepared = host.agents().prepare(runId, deployment, request, firstAcceptedAt);
// Atomically retain inputId, canonical input digest, prepared start, storage domain/generation and workspace claim.
// Start only after that commit; after restart, read the original prepared value.
host.agents().start(prepared);
```

应用根据确切部署计算 `applicationArtifactSha256`，覆盖运行时、适配器及应用实现，不使用可变版本别名。准备步骤固定预算起点、截止时间、历史绑定、初始证据引用及流程摘要。它不创建 Process、不调用模型和工具，但保留的初始证据仍须防止被清理。

恢复检查确切的原制品及初始状态。历史能力或证据不可用时拒绝创建，不得替换新绑定或延长期限。这项准备契约不负责将已有 Run 路由到工作进程；每个工作进程仍需能解析历史部署及其 `nativeArtifactDigest`。

在原 Run 及首次创建证据仍保留的期间，重试相同 `DurableAgentPreparedStart` 会返回原 Run 当前视图，不再次执行，也不重置预算。不同的合法意图返回 RUN_ALREADY_EXISTS。缺少普通启动凭据的旧 Run 或严格事务参与方式创建的 Run 仍拒绝重复创建。所有准备校验仍需通过。

`getRun(runId)` 为空不能证明从未创建，因为 Run 可能正在清理或已经删除。只有能够证明处于启动恢复窗口、禁止清理且存储世代未变化时，才允许重试原准备值。窗口结束或数据库替换、恢复的来源不确定时，保留待核验状态。普通便捷 start 每次都会选择新的预算起点。

批准工具前，认证操作者并检查原租户及 Run 权限。Wait 凭据保留在服务端：

```java
var pending = inbox.pending(runId);
inbox.complete(runId, eventId,
        DurableToolApprovalDecision.approve(authenticatedActor, auditReason), host.agents());
```

`pending()` 最多列出 100 个 Inbox 展示项目，并不授予执行权限。`requestRef` 引用确切审批内容，经授权的应用可以通过 `EvidenceDocuments` 读取 `DurableAgentFrame.toolApprovalRequest()`，按披露策略展示。不要记录 Frame、正文或密钥。相同决定可以重试，冲突决定会被拒绝。Outbox 投递按事件 ID 去重，不假设顺序。

使用 `DurableToolAdmissionDecision.requireApproval(..., deadline)` 可设置绝对业务审批截止时间。未设置时，首次受理默认为当前时间加 24 小时。实际截止取业务和 Run 截止中较早者，向下对齐毫秒，并与原交互及 Wait 一起保存。恢复不重新计算。

预留交互或 Managed 准备前，通过 `DurableScheduleTime.requireWaitDeadlineAt` 校验合并后的实际截止时间。可持久化范围为 1000-01-01T00:00:00Z 至 9999-12-31T23:59:59.499Z，包含两端。实际截止超出范围时，以 `HOST_FAILURE/tool-admission.invalid-deadline` 结束批次。如果有限 Run 截止将 Instant.MAX 业务截止限制在范围内，仍然有效。

CompileFlow 在应用完成载荷后，通过 `outcomeVariable` 写入已提交的 `WaitOutcome`（COMPLETED 或 TIMED_OUT），它不决定业务是否批准。Longo 为每个交互固定原标识：审批或问答使用 `requestRef`，Context/Child 控制器每轮使用 load Effect ID 作为 `waitRequestId`，子任务收集使用 prepare/tool Effect ID。控制器状态相同不代表两次等待可以互换。

Longo 保存原决定、Wait 结果及首次应用观察时间（`observedAt`），采用前重新读取唯一获胜回执。`observedAt` 不同于原生 Store 的 `resolvedAt`；较晚的应用观察不会改变历史决定是否按时。新业务截止可基于该观察时间，但派发仍需检查当前权限、取消及截止时间。后续 Effect 使用明确保留的输入，而不是隐式读取上一次 Wait 元数据。

Run 截止导致到期时返回 `LIMIT_REACHED/budget.duration`，业务审批先到期则返回 `approval.expired`。毫秒级相同截止按 Run 限制处理。Inbox 扫描不能覆盖原生超时决定。

### Child collect 的截止与恢复

对于 `child_collect`，按期交付表示父端已经核实并保存完整子任务交付，且 DELIVERED 观察的 `observedAt` 严格早于 `PreparedCollect.deadline`。父端持有权限锁，在核对子任务终态和材料后读取 PostgreSQL `clock_timestamp()`。观察、交付链接及回执一同提交；该时间是事务内决定时间，而不是提交完成时间。

子任务完成、发送通知、CompileFlow Wait 结束或后继 Effect 开始，都不等于按时交付。`delivery_ref` 和 `delivery_effect_id` 一次性同时写入；后者通过原 Run、`pg-child-observe` 和原任务请求定位确切回执。校验 DELIVERED 状态及原摘要，按任务/Turn 生命周期保留回执。证据缺失或不匹配是完整性错误，而非业务到期。

| 已保存事实 | 收集决定 |
|---|---|
| 截止前观察到交付，Wait 已完成 | 收集原交付 |
| 截止前观察到交付，通知迟到导致 Wait 超时 | 仍收集原交付，原生 TIMED_OUT 保持不变 |
| 截止时或之后观察到交付 | 不论 Wait 如何结束，记录 CHILD_SOURCE_UNAVAILABLE |
| 无交付，Wait 超时 | 记录 CHILD_SOURCE_UNAVAILABLE |
| 无交付及既有处分，Wait 却已完成 | 拒绝不一致证据 |
| 同一收集 Effect 已有决定 | 复用原决定 |
| 原任务已有结算、关闭或取消处分 | 保留该处分 |

数据库时钟回退不能使原本迟到的观察变为按时。子任务终态不代表父端收到交付。超时 Wait 不携带载荷，不能复用旧 `childCollectWake`。首次 `Collected.observedAt` 记录收集时间，并非之前的交付时间。收集只返回已接受材料，不表示后续接纳，也不允许增加预算、延长截止或产生新副作用。

宿主分别接收事件投递和交互维护角色；示例为两者借用同一个 Inbox。鉴权、路由或遥测装饰后的投递器不自动提供维护角色。PostgreSQL Inbox 每轮最多扫描 100 项，固定数据库截止及排序上界。单条解密、解析或清理失败时保留该项并继续；数据库不可用时暂停。游标只是可重建的内存提示。

监控 `interactionDeliveryHealthy()` 和 `interactionDeliveryFailure()`；完整无错误的一轮扫描结束后恢复健康。诊断不含明文、Wait 凭据或原始异常。另行监控原生 Effect、Outbox 和 Run。自定义 `DurableOutboxSink` 需要提供持久接收、凭据保护和展示状态收敛。

`stop()` 停止本地领取工作及到期投递；`close()` 关闭宿主自建资源。应用负责关闭借用的 DataSource、Store、部署来源和 Inbox，并管理密钥。连接池提供空闲自动提交连接，并限制获取连接、socket 及网络等待。SQL 查询超时无法限制连接池等待。同步工具与核验适配器需遵守截止和中断。

## 存储与部署约束

共享 Durable Store 的 Host 必须使用相同的证据域、Inbox 域和密钥，并能够解析原部署。Longo 表中的租户列不能隔离原生内核；不同信任域使用独立存储。

| 证据限制 | 上限 |
|---|---|
| 内容块 | 256 KiB |
| 逻辑文档 | 128 MiB |
| 展开后的 JSON 节点 | 1,000,000 |
| 逻辑嵌套及引用深度 | 128 层 |
| 单次展开读取的块访问次数 | 200,000 |
| 单次读取的展开块字节 | 256 MiB |

正文按结构分块并复用相同块。小数组片段和有界标量对象可以内嵌。发布引用前检查展开读取限制，内嵌值也计入限制。有界读取缓存只在已授权读取范围内复用，命中仍计入展开预算。

只保存已确认回执；相同回执重试保持幂等，标识重用或观察冲突时失败。重放结果同时检查引用的 Frame；缺失字节或摘要不符是完整性错误，不代表没有执行。

限制数据库角色任意修改正文或回执。Longo 不自动清理这些材料，不要删除 Run 或回执仍引用的块。原生已消费 Effect/Wait 的保留期独立配置；保留整个 Run 不意味着保留所有执行记录。见[保留与故障域](SAME_POSTGRESQL_PROFILE.zh.md#保留与故障域)。

安装全新 schema，并保留活跃 Run 所需的准确制品。数据库故障切换/PITR、外部资源隔离以及长时间容量需要针对实际部署验证，不会仅因配置集成而获得保证。

## 同 PostgreSQL Session profile

[同 PostgreSQL 模式](SAME_POSTGRESQL_PROFILE.zh.md)说明原子受理、会话写入门禁、已接纳记录的发布、投影及 NO_SESSION 执行。原始受理回执与终态结算分开。当前使用完整 Frame schema 4。来源选择、原生执行接纳和实际模型派发分别记录，包括历史 Child 来源及有界原生 Effect 观察。

数据库恢复、原写入方隔离及独立目标回执核验见 [PostgreSQL 恢复演练](POSTGRES_RECOVERY_DRILL.zh.md)。

## 工具终态契约

Local 和 Durable 均优先处理 STOP、UNKNOWN 和输出拒绝，再考虑 `completesRun`。成功结束型工具提交已接纳的纯文本最终消息，为未执行调用记录跳过结果，不再请求模型。这条路径使用工具输出 schema，不进入 Agent 模型回答 schema 或最终接纳 Gate。资源内容或超长完成表示导致明确失败，完整工具结果仍保留。STOP 诊断为独立、有大小限制的非空文本；多模态工具结果保持原样。

Durable UNKNOWN 使用原生 Effect 恢复。raw receipt 记录适配器观察，result receipt 记录归约结果；两者单独都不能证明原生 Effect 结果已经提交。

## 验证

构建配套制品（包括 compileflow-tbbpm、compileflow-durable-runtime、compileflow-durable-postgresql）后，使用专用 PostgreSQL 实例运行开发检查：

```sh
./mvnw -Pcompileflow-durable -pl :longo-durable -am clean verify

export LONGO_DURABLE_TEST_URL=jdbc:postgresql://127.0.0.1:55439/compileflow_agent_test
export LONGO_DURABLE_TEST_USER=postgres
export LONGO_DURABLE_TEST_PASSWORD=your_test_database_password
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am clean verify
python3 scripts/test_verify_durable_conformance.py
```

发布验证按照[配对构建工作流](../../../.github/workflows/compileflow-upstream.yml)和[严格报告检查器](../../../scripts/verify-durable-conformance.py)执行。除单库开发配置外，分别准备以下隔离测试数据库：

- `LONGO_PROTOCOL_TEST_URL`、`LONGO_DURABLE_APPLICATION_TEST_URL`、`LONGO_SCOPED_TEST_URL`、`LONGO_ADMISSION_CRASH_TEST_URL`。
- `LONGO_MATERIAL_STORAGE_TEST_URL`、`LONGO_DURABLE_HOST_ISOLATION_TEST_URL`、`LONGO_MANAGED_MAIN_TEST_URL`。
- `LONGO_MANAGED_OBSERVATION_TEST_URL`、`LONGO_MANAGED_CONTROL_TEST_URL`、`LONGO_MANAGED_SESSION_UPDATE_TEST_URL`、`LONGO_MANAGED_TURN_PAUSE_TEST_URL`。
- `LONGO_MANAGED_RESULT_CONNECTION_TEST_URL`、`LONGO_MANAGED_TURN_PUBLICATION_TEST_URL`、`LONGO_MANAGED_CONNECTION_TEST_URL`。

恢复演练另需 `LONGO_RECOVERY_ADMIN_URL`、管理权限和 PostgreSQL 工具；独立 Session 集成测试使用工作流中的 `longo.test.postgres.*` 属性。完整构建前记录 `build_start=$(date +%s)`，生成全部报告后运行：

```sh
python3 scripts/verify-durable-conformance.py \
  --reports-not-before "$build_start" --output target/durable-conformance-evidence.json
```

未配置 URL 时普通数据库测试会跳过；严格报告检查拒绝缺失、过期、失败或跳过的必需用例，并记录配对制品摘要。默认测试用户为 postgres、密码为空；请显式配置测试连接。测试会故意改变数据并创建外部账本，切勿指向生产库或共享业务库。以实际报告判断候选版本是否通过所需场景。

## 产品接入与验收边界

同 PostgreSQL 应用已提供原子受理、请求回执及会话投影。业务应用仍需接入自己的身份、权限、审批界面和运维入口。底层流程支持 Question Wait 和回执，正式 Session Interaction API 当前只开放工具审批，不能因为流程有 Question 路由就直接开放问答输入。

工作区隔离、数据库故障切换、容量及保留需要在真实环境验证。执行语义见[架构文档](../../../docs/architecture/LONGO_ARCHITECTURE.zh.md)。

## 可选的同库部署契约与业务恢复

使用[同 PostgreSQL 受理与投影](SAME_POSTGRESQL_PROFILE.zh.md)实现同库事务。已认证宿主构造 `ScopedDurableAgentService`，使用现有服务保护查询、控制、决定及投影。不要把未限制范围的 API 直接暴露给浏览器。

使用[业务恢复](BUSINESS_RECOVERY.zh.md)选择目标业务幂等及证明契约。本地 Desktop 使用独立的文件型 Session 存储，不参与 PostgreSQL 原子事务。
