# Durable Agent

[English](README.md) | 简体中文

Longo 通过 CompileFlow 的 `DurableProcessEngine` 执行持久化 Agent 流程。

## 权威边界

- Durable：Run、程序计数器、Effect、Wait、租约、重试、对账、Operator。
- Agent：准确部署绑定、Step/Provider/Tool 观察、纯因果归约、业务结果。
- Evidence Store：内容寻址的不可变正文与回执，不管理 Run 状态。
- Inbox：加密保存 Outbox 事件和 Wait 凭据，投递认证决策并收敛展示；期限由内核 Wait 事务裁决。
- Local：不依赖 PostgreSQL 或 Durable，不被强制改成持久流程。

Process 和 Effect 输入输出只携带小型 continuation。每次外部观察先提交原始回执和观察时间，
再提交确定归约后的 continuation 回执；没有回执不等于没有执行。
业务超时不会把 UNKNOWN 改成成功；对账有独立 30 秒 I/O 期限。
普通 shell 不因拥有 Durable 租约就变得可以自动安全重试。

## 模型暂态进度

模型 binding 可通过 `withProgress(DurableModelProgressDelivery)` 连接应用拥有的有界异步 consumer。
进度只作本次运行的展示，保留原 Run/Turn/Effect，不进入提交事实、恢复或结果采用。
慢 consumer、断开和观察异常不改变模型结果；装配、关闭顺序和独立消费示例见[暂态进度契约](TRANSIENT_MODEL_PROGRESS.zh.md)。

## 异步业务操作

普通 `DurableToolExecutor` 返回一次终态结果，reconciler 只用于该 Effect 的故障恢复。
需要长时间等待的业务可组合公开 CF `Effect → Wait → Effect`，由原生 Wait 和 Outbox 管理等待与交付。
[独立消费例证](../../../examples/durable-async-operation-standalone/README.zh.md)提供强类型请求/回执、真实 PostgreSQL、跨 JVM 恢复与期限对抗验收；
它使用本地可控业务账本，不代表真实第三方 SaaS 的故障矩阵已验收，也没有让任意现有 Tool 自动挂起。
源码核实、权威边界和将来通用 Tool 协议的完整演进面见[异步业务组合](ASYNC_BUSINESS_OPERATIONS.zh.md)。

## 固定流程与可选 controller

当前只维护两张固定图，发布材料、注册要求、受理和恢复使用同一份精确源码摘要。

| 流程 | 启用能力 | 原生启动输入 |
| --- | --- | --- |
| Plain（`durable-agent`） | 无 Context、无 Child | 仅 foreground continuation；不要求 controller deadline 或 controller authority |
| Managed（`durable-agent-managed-v1`） | Context、Child，或两者 | 一个 foreground、一个冻结 controller deadline，以及每个已启用分支的原始 continuation |

`managedBranches.enabledMask` 的 1、2、3 分别表示仅 Context、仅 Child、两者；全部关闭时使用 Plain。
未启用的分支没有 origin 或证据根，也不解析对应 authority。仅 Context 的普通 Tool 直接执行，
不经过 Child collect prepare，也不保存空的 Child collect 回执；实际启用 Child 时仍保留原 collect 协议。
Context 的 Wait 使用原 load Effect 身份和冻结 deadline，恢复不重新生成请求或延长期限。

低层 Managed preparation 保留同一 Session 的 foreground 和已启用分支的初始根。Origin 从该 Run、
foreground frame 和 controller deadline 派生；恢复前核对完整 LOAD Frame、原 request 时长和可选绝对 deadline。
普通调用仍使用现有 Plain preparation；没有新增 controller 框架或应用必须实现的 SPI。

## 装配

需要请求幂等、持久 Session、下一轮历史和后台通知的产品，优先使用官方
`PostgresDurableAgentApplication`，见[同 PostgreSQL profile](SAME_POSTGRESQL_PROFILE.zh.md)。
普通请求在同一事务内创建 CF Run；CF 自己保存、发现和恢复执行任务，Host 不再建立同义任务队列。
以下 `DurableAgentHost` 低层接线保留给无 Session 或已有独立业务装配的集成。

应用自行提供 PostgreSQL JDBC、连接池、上游 `compileflow-durable-postgresql`、
准确的 `DurableAgentDeploymentSource` 和持久 AES 密钥。密钥必须由受保护的配置/KMS 管理，
不能每次 Host 启动时随机生成。Schema 由部署步骤安装，不在业务请求或 Host 构造时隐式建表。

需要安装的 classpath migration：

- `db/compileflow-durable/postgres/migration`：上游内核，使用自己的 migration history。
- `db/longo/durable`：Agent 内容、回执和加密 Inbox，使用独立 history。

以下变量由应用装配层注入，不包含任何默认凭据：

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

低层 Host 必须显式选择发布策略；这里的 `DurableAgentPublication.NONE` 不发布 Session prefix。
需要采用提交前缀的官方 PostgreSQL 应用会显式装配 `ACCEPTED_PREFIX`。

调用方先持久保存 `runId`。Start 响应丢失后查询 `host.agents().getRun(runId)`，
不要盲目重复 Start；Run ID 是恢复句柄，不是可复用幂等键。

需要覆盖“产品受理已提交、Process 尚未创建”的窗口时，使用冻结启动输入：

```java
var host = new DurableAgentHost(
        new PostgresDurableStore(dataSource), evidence, deployments, inbox, inbox,
        Clock.systemUTC(), configuration -> {}, applicationArtifactSha256,
        DurableAgentPublication.NONE);
var prepared = host.agents().prepare(runId, deployment, request, firstAcceptedAt);
// 产品原子保存 inputId、规范化输入摘要、prepared、存储域/世代及工作区逻辑占用。
// 保存成功后才可创建 Process；重启读取原 prepared，不重新 prepare。
host.agents().start(prepared);
```

`applicationArtifactSha256` 是宿主解析的不可变应用部署摘要，必须覆盖 Agent runtime、
adapter 及其应用实现，不能使用可变版本别名。PreparedStart 固定预算起点、deadline、
历史 binding、初始证据引用和流程源码摘要；恢复前校验工件及完整初始状态，使用精确源码启动。
历史能力、工件或正文不可用时拒绝创建，不替换为当前配置，也不延长 deadline。
准备步骤不创建 Process、调用模型或执行工具，但会保存初始证据；未启动 admission 也是 GC 保留根。
此项校验保护尚未创建 Run 的冻结启动；它不是 worker 的版本路由门禁。已有 Run 的恢复仍要求
历史 deployment resolver、binding 中的 `nativeArtifactDigest` 和宿主部署策略保持兼容。

在原 Run 和首次创建证据仍保留时，重放同一 `DurableAgentPreparedStart` 返回原 Run 的当前视图，
即使它已推进或完成，也不会重置预算或重新执行。不同的有效启动意图仍返回 `RUN_ALREADY_EXISTS`；
旧 Run 或通过严格事务参与路径创建、没有普通启动凭据的 Run 也保持严格重复拒绝。当前应用工件、
历史能力和初始证据校验仍然执行，已有 Run 不会绕过这些 Longo 约束。

`get(runId)` 为空不能证明从未启动：retention 正在清理或已经删除原 Run 时也会返回空。
只有产品能证明仍处于禁止清理、存储世代未变化的启动恢复窗口，才允许重试同一 prepared。
超过恢复窗口或更换/恢复数据库后来源不明时，进入待核对状态，不能自动重新派发，也不能复用 RunId。
该行为不改变上面 convenience Start 每次选择新预算起点的语义；本 facade 不实现隐式重试循环或永久幂等账本。

完成审批前，应用必须认证 actor，并授权该租户/Run 的访问；浏览器不得持有 Wait token：

```java
var pending = inbox.pending(runId);
inbox.complete(runId, eventId,
        DurableToolApprovalDecision.approve(authenticatedActor, auditReason), host.agents());
```

`pending()` 是最多 100 项的 Inbox 投影，不是执行权威。`requestRef` 指向精确审批正文；
应用授权后可通过 `EvidenceDocuments` 读取对应 `DurableAgentFrame.toolApprovalRequest()`，
再按产品披露策略展示。不要把 frame、正文或密钥写入日志。
同一决策重试由内核幂等处理，冲突决策拒绝。Outbox 无顺序保证，事件按 ID 去重。

审批 Gate 可通过 `DurableToolAdmissionDecision.requireApproval(..., deadline)` 提供绝对业务期限。
未提供时，首次准入使用当前时间加 24 小时；取业务期限与 Run 期限的较早者，向下对齐到毫秒，
一次冻结到审批正文、interaction 与 `toolApproval` 的 `deadlineAt`，恢复不重新计算。
最终有效期限在预留 interaction 和调用 Managed preparation 前，通过 CF 的
`DurableScheduleTime.requireWaitDeadlineAt` 校验。当前可持久化范围为
`1000-01-01T00:00:00Z` 至 `9999-12-31T23:59:59.499Z`，包含两端点。
超出该范围的有效期限以 `HOST_FAILURE/tool-admission.invalid-deadline` 结束原 Tool batch。
校验作用于合并并对齐后的有效期限：业务期限即使为 `Instant.MAX`，只要被有限 Run 期限约束到合法范围，仍可正常审批。
即使未运行 Inbox 扫描，晚到决策也不能绕过内核到期裁决。

`WaitOutcome` 由内核通过 `outcomeVariable` 映射到 INNER 变量，仅表示 `COMPLETED` 或 `TIMED_OUT`。
恢复时内核在应用 completion payload 后写入已提交 outcome；它不等于业务审批同意或拒绝。
Longo 在 Wait 前冻结业务请求身份与原 deadline：审批/问答使用精确 `requestRef`，
context/child controller 每轮使用原 load Effect ID 作为 `waitRequestId`，child collect 使用原 prepare/tool Effect ID。
通知、唤醒和原始回执都校验该身份；相同 controller 状态的两次等待仍有不同请求身份。
Agent 先保存原决定、outcome 与首次应用观察时间 `observedAt`，重读唯一获胜回执后才采纳、归约。
`observedAt` 不是 CF Store 的 `resolvedAt`，也不用于重新判断旧响应是否按时；
审批/问答响应的历史按时完成由已提交 outcome、同一冻结请求与 deadline 验证。新业务 deadline 以该次应用观察为基准，
真正 Tool/Source 派发仍检查当前授权、取消和期限。后继 Effect 不通过隐式上下文读取原 Wait 元数据。
到期由 Run 期限约束时返回 `LIMIT_REACHED/budget.duration`，业务审批先到期时返回
`approval.expired`；同一毫秒的期限按 Run 约束处理。

### Child collect 的截止与恢复

`child_collect` 的截止资格由 Longo 的原交付事实决定：父 authority 已核实并保存完整 child delivery，
且该 `DELIVERED Observation.observedAt` **严格早于**原 `PreparedCollect.deadline`。
这里的时间在持有父 authority 锁、核实子终态和保留交付材料后由 PostgreSQL `clock_timestamp()` 取得；
观察、交付链接和原回执一起提交，回滚没有交付事实。它是原观察事务内的决定时间，不是事务 commit timestamp。
子自身完成、网络发出通知、CF Wait 结束、后继 Effect 开始均不能替代这个时间。

原 work 的 `delivery_ref` 与 `delivery_effect_id` 同时首次写入且不可改写。
后者与原 Run、`pg-child-observe` 操作和原 work request 精确定位既有回执，
并核对其 DELIVERED 状态及原交付摘要；不按“最近一次观察”查询，不读取当前时间代替原时间。
回执与原 work/Turn 同生命周期保留；缺失、内容或身份不符属于完整性错误，不能当作业务到期。

| 持久事实 | 首次 collect 决定 |
| --- | --- |
| 原交付观察早于截止，CF Wait 已完成 | 收集该原交付 |
| 原交付观察早于截止，通知晚到导致 CF Wait 超时 | 仍收集该原交付，CF 的 TIMED_OUT 保持不变 |
| 原交付观察等于/晚于截止，无论 CF Wait 以何种原因结束 | 保存 CHILD_SOURCE_UNAVAILABLE 到期决定 |
| 无原交付，CF Wait 超时 | 保存 CHILD_SOURCE_UNAVAILABLE 到期决定 |
| 无原交付和既有处分，CF Wait 却已完成 | 完整性错误，拒绝推测来源 |
| 同一 collect Effect 已有决定 | 重用原决定；后到交付不能翻转它 |
| 原 work 已有 settlement、closure 或 cancel 处分 | 保留该处分，不能借晚恢复重新采纳 |

数据库墙上时钟的先后观察可能回退；原交付观察已经晚于截止，即使随后 CF 在回退后的时钟下接受完成，
该原交付仍没有业务资格，返回到期决定。不能从 COMPLETED 反推出另一条业务事实必然按时。

这一定义覆盖“父端已保存交付、唤醒或恢复晚到”的窗口；子 Turn 已终态但父端尚未观察，
不等于已按期交付。CF Wait 的完成原因与 Longo 的交付资格是不同事实，超时载荷仍为空，
不会使用陈旧 `childCollectWake`。`Collected.observedAt` 仍是首次 collect 应用观察时间，
与用于截止资格的原 delivery 观察时间分开。

收集只返回已接受材料，不等于 adoption，也不增加 Run/Tool 预算、延长期限或授权新副作用。
当前权限、取消与后续执行门禁仍由原 authority 校验。上述证据和规则属于 Longo；
CF 的通用 Wait 协议无需承载 child 身份、业务交付时间或采纳状态。

装配时分别传入 delivery 和 interaction-maintenance 角色，Host 启动后运行维护角色的持久到期决策投递；该扫描只帮助展示和收敛。
上例由同一 `inbox` 承担两个角色。delivery 使用鉴权、路由或观测装饰器时，维护角色仍需显式绑定，不能依赖装饰器暴露底层 Inbox。
PostgreSQL Inbox 每次最多处理 100 项，每轮固定数据库截止时间和排序上界；单条解密、解析或
清理失败会保留该记录并继续扫描，数据库不可用则停在当前项等待恢复。游标只是可重建的内存提示。
监控 `interactionDeliveryHealthy()` 和安全诊断 `interactionDeliveryFailure()`；只有完整无错误
周期结束才恢复健康。诊断不包含明文、Wait token 或原始异常消息。还需监控上游 Operator 的
Effect/Outbox/Run 状态；Inbox 坏项不会改变内核 Wait 的到期裁决。
自定义普通 `DurableOutboxSink` 必须提供持久接收、凭据保护和产品状态收敛。

`stop()` 停止当前节点的工作获取和到期投递；`close()` 关闭节点自建资源。
DataSource、store、deployment source、Inbox 和密钥属于应用，Host 不关闭它们。
连接池必须提供自动提交连接，并限制获取连接、socket 和网络等待；SQL query timeout
本身不能限制连接池等待。同步 Tool 和外部对账适配器必须遵守 deadline/interrupt。

## 存储与部署约束

- 共享一个 Durable Store 的所有 Host 必须使用相同 evidence domain、Inbox domain/密钥和
  准确 deployment resolver。Agent 表的 tenant 标签不构成内核多租户隔离；不同信任域使用独立内核存储域。
- 内容块最多 256 KiB；逻辑证据文档最多 128 MiB。正文按结构分块，已有块复用，缓存不是事实来源。
- 发布证据引用前验证展开后的读取预算；小数组片段和有界标量对象直接打包。
  写入与读取均限制最多 100 万个逻辑 JSON 节点、128 层逻辑嵌套；inline 值也受相同约束。
  读取缓存仅在同一个已授权读取范围内复用且有界，命中仍完整计费 20 万次块访问、256 MiB 展开块字节和 128 层引用深度预算。
- 仅已确认结果可以生成回执；重复的相同回执幂等，身份重用和冲突观察失败关闭。
- 回放结果回执时也验证其引用的 Frame 证据；正文缺失或摘要不符不会被当成“未执行”而重派。
- 应用数据库角色应禁止任意修改内容/回执。本模块不自动清理 Agent 正文和回执；禁止删除任何仍被 Run/回执引用的块。
  CF 的已消费 Effect/Wait retention 独立配置，保留 Run 不等于保留其中全部执行记录；见[保留与故障域](SAME_POSTGRESQL_PROFILE.zh.md#保留与故障域)。
- 全新 schema 直接部署。准确工件必须保留到相关活跃 Run 结束，这是恢复正确性，不是历史 API 兼容。
- 不提供数据库 failover/PITR、外部资源 fencing、1000 轮压测已经完成的保证。

## 同 PostgreSQL Session profile

显式部署的原子受理、Session 门禁、accepted publication、投影与 NO_SESSION 路径见
[同 PostgreSQL profile](SAME_POSTGRESQL_PROFILE.zh.md)。该路径复用 native CF Run；
原始 request receipt 与 Session settlement 分开，默认完整保留已受理事实。
当前只使用完整的 canonical frame schema 4；输入选择、CF 接受执行状态、Provider 派发分别
由各自的原始事实证明。历史 Child 来源校验和单次原生 Effect 观察的范围也由该 profile 明确定义。
部署恢复的真实旧快照、原 writer 隔离和独立业务水位核实见
[PostgreSQL 恢复演练](POSTGRES_RECOVERY_DRILL.zh.md)。

## 工具终态合同

Local 与 Durable 使用共同的结果分类：STOP、UNKNOWN 和工具输出拒绝优先于 `completesRun`。
已准入的成功完成工具提交纯文本最终消息，并为剩余调用保存 skipped 结果，不再调用 Provider。
这是显式工具完成边界，不进入模型最终回答的 Gate/Agent outputSchema；工具自己的输出 schema 仍生效。
资源内容或超长完成表示成为明确工具失败，完整工具结果仍保留，不静默丢弃资源。

STOP 的诊断是独立的非空有界摘要，多模态结果仍原样进入工具消息。
Durable 的 UNKNOWN 继续交给原生 Effect 恢复；不能为了对齐 Local 终态而绕过对账。
raw receipt 保存的是 Adapter 观察（可能已包含输出拒绝处理），result receipt 保存归约结果；
两者都不证明内核已经提交该 Effect。

## 验证

使用当前 upstream 构建产物，安装 `compileflow-tbbpm`、`compileflow-durable-runtime`、
`compileflow-durable-postgresql` 及其 reactor 依赖后，可先在本仓库运行以下单库开发验证：

```sh
./mvnw -Pcompileflow-durable -pl :longo-durable -am clean verify

export LONGO_DURABLE_TEST_URL=jdbc:postgresql://127.0.0.1:55439/compileflow_agent_test
export LONGO_DURABLE_TEST_USER=postgres
export LONGO_DURABLE_TEST_PASSWORD=your_test_database_password
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am clean verify
python3 scripts/test_verify_durable_conformance.py
```

完整发布证据按[配对 upstream workflow](../../../.github/workflows/compileflow-upstream.yml)执行；
该流程要求固定的 upstream commit，为各合同创建独立数据库，并运行完整的 reactor/profile 和证据校验。
严格 verifier 在上述配置之外还要求以下隔离数据库 URL：

- `LONGO_PROTOCOL_TEST_URL`、`LONGO_DURABLE_APPLICATION_TEST_URL`、`LONGO_SCOPED_TEST_URL`、`LONGO_ADMISSION_CRASH_TEST_URL`。
- `LONGO_MATERIAL_STORAGE_TEST_URL`、`LONGO_MANAGED_OBSERVATION_TEST_URL`、`LONGO_MANAGED_CONTROL_TEST_URL`。
- `LONGO_MANAGED_SESSION_UPDATE_TEST_URL`、`LONGO_MANAGED_TURN_PAUSE_TEST_URL`、`LONGO_MANAGED_RESULT_CONNECTION_TEST_URL`。
- `LONGO_MANAGED_TURN_PUBLICATION_TEST_URL`、`LONGO_MANAGED_CONNECTION_TEST_URL`。

恢复演练还需 `LONGO_RECOVERY_ADMIN_URL` 及配套权限和 PostgreSQL 工具；Session 集成测试的独立库、
`longo.test.postgres.*` 系统属性与全部必需报告也按该 workflow 配置。单库开发测试的跳过项不能计为发布通过。
本地复现完整流程时，必须在完整构建开始前记录 `build_start=$(date +%s)`，全部必需报告生成后再执行：

```sh
python3 scripts/verify-durable-conformance.py \
  --reports-not-before "$build_start" --output target/durable-conformance-evidence.json
```

数据库测试必须使用隔离测试库；用户名默认 `postgres`，密码默认空，可用上述变量显式配置。
未设置 URL 时普通 Maven 测试跳过数据库测试；严格证据门禁和 upstream CI 会拒绝缺失、过期、
失败或跳过的必需用例，并记录配对 CompileFlow JAR 摘要。测试创建独立外部工具账本并刻意损坏
本次测试的证据；不要把 URL 指向生产或共享业务库。

审批期限、进程强杀、外部写入故障窗口及 JDBC 回执丢失由外部 conformance 场景验证。具体资格以实际候选的执行结果为准。

## 产品接入与验收边界

官方同 PostgreSQL 应用已提供原子受理、原请求回执与 Session 投影，具体合同见
[同 PostgreSQL profile](SAME_POSTGRESQL_PROFILE.zh.md)。业务产品仍需把这些服务接到已有的身份、授权、审批和运维入口。
低层固定流程提供 question Wait 与原始问答回执；当前正式 Session Interaction 入口提供 Tool approval，
不能把低层 question 能力等同于已完成的 Session ask-user/input 产品接入。
工作区资源的实际 fencing、数据库 failover 故障矩阵、长期容量与保留验收仍需按目标部署举证，
不能以 adapter 测试替代部署资格。执行语义见 [架构文档](../../../docs/architecture/LONGO_ARCHITECTURE.zh.md)。


## 可选的同库产品合同与业务恢复

[同 PostgreSQL 受理与 Session 投影](SAME_POSTGRESQL_PROFILE.zh.md) 提供原请求 receipt、原子创建 Run、accepted emission 投影与 terminal settle。`ScopedDurableAgentService` 由 Host 按已认证 scope 构造，统一保护查询、控制、决定与投影；它借用已有服务，不启动第二个执行器。浏览器不直接访问未限定 scope 的底层服务。

[业务恢复适配](BUSINESS_RECOVERY.zh.md) 说明业务键、可信证明、最终参数授权和有限窗口的真实边界。新能力显式选择，不将桌面 SQLite admission 宣称为跨 PostgreSQL 原子事务，不替换既有正确的本地保存合同。
