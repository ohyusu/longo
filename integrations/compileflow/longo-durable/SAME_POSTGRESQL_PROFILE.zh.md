# 同 PostgreSQL 原子受理与 Session 投影

[English](SAME_POSTGRESQL_PROFILE.md) | 简体中文

如果应用需要持久化会话，并要求请求受理记录与 Run 原子提交，可以选择此部署模式。会话服务与 CompileFlow Store 使用同一个 PostgreSQL 事务。同一个 Session 的规范记录只能由一个组件写入。

## 最小内核边界

CompileFlow 执行 Run、记录已接纳 Turn、Effect 和 Wait，并处理停止及封存。其发布接口只保存有大小限制的不透明 `(schema, payload, digest)` 记录、递增序号和终态 `finalSequence`。只有取得当前 Run 租约的 Turn 才能同时提交候选记录及续接状态。外部观察或 Longo 回执本身不能证明执行已被接纳。

Longo 管理会话头部、原受理记录及不可变会话事实。尚未释放的受理记录就是该会话的写入门禁。排队记录保存尚未成为 Run 的输入；后台记录关联 Run 和结果通知。它们不维护第二份执行状态。`SessionMutation` 使用独立幂等命名空间，在门禁空闲时追加明确的编辑或核验记录，不覆盖旧消息。

## 部署与装配

先[构建配套的 CompileFlow 依赖](../README.zh.md)，安装 `db/compileflow-durable/postgres/migration` 和 `db/longo/durable` 的迁移，分别使用独立 Flyway 历史。Longo 初始 `V1__evidence.sql` 创建计量、原子受理和投影、排队、后台任务及执行域所需表。启动应用前安装 schema。

使用 `PostgresDurableAgentApplication`，通过同一个借用的 DataSource 装配 CF Store、证据、加密 Inbox、受理、历史、投影、排队推进和结果通知。应用负责自有扫描器和原生 Host，接入方不需要再写恢复工作进程。

```java
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;

try (var app = new PostgresDurableAgentApplication(dataSource, authenticatedScope,
        persistentAesKeyBytes, historicalDefinitions, applicationArtifactSha256)) {
    var client = app.scoped(currentAccess);
    var command = new DurableAgentCommand(requestId, exactBindingDigest, request,
            sessionId, null, absoluteBusinessDeadline);
    var receipt = client.submit(command); // Commit receipt, INPUT and CF Run together.
    app.start();                         // CF workers discover and advance committed Runs.
    // On lost HTTP acknowledgment, repeat the same command to read the original receipt / RunId.
}
```

重试时保留原请求 ID、消息 ID 和正文、预算、定义摘要、目标及历史策略。重新调用 `AgentRequest.text()` 会产生不同的消息 ID。Session 忙时 `submit` 拒绝；Run 已提交但暂时没有空闲 Worker 时，执行义务已经保存，不需要额外排队。使用 `client.enqueue(command, expiresAt)` 记录排队输入，不直接创建 Run。会话空闲且输入到达队首后，由推进者按已固定的历史策略选择历史。

`durable.admission` 中的类型描述命令、回执、排队输入、后台任务及通知。定义摘要必须标识确切 `DurableAgentBindingIdentity`，不能使用可变别名。每个 Worker 必须能解析所保留的历史部署。

标准装配要求专用数据库、public schema、一个固定认证范围及持久的 32 字节 AES 密钥。构造时校验范围和密钥指纹，拒绝其他域、其他密钥或没有 Longo 受理记录的原生 Run。同域兼容 Host 可共享 Store。DataSource 借出空闲自动提交连接，而不是正在参与其他事务的连接，并配置连接获取、连接和 socket 截止时间。构造时 Worker 尚未启动；`start()` 才领取工作，`stop()` 后可重启，`close()` 关闭自有资源并拒绝新的高层受理。数据库记录仍保留。

应用将原生 Host 的真实 engine 绑定到 PostgreSQL 受理门面。`app.scoped(currentAccess)` 绑定当前权限检查。投递与交互维护是独立借用角色，投递装饰器不会自动提供维护能力。计量模型的生成入口和接纳证据读取器使用同一模型 ID 及固定策略，两者都保留当前路由与授权。通过应用关闭自建扫描器及 Host，不单独关闭借用 engine。DataSource、Store、历史来源、外部模型和工具仍由应用管理。

可运行的部署见 [Managed 参考应用](../../../examples/longo-example-managed/README.zh.md)及 [Managed 安装指南](../../../packaging/managed/README.zh.md)。

以下底层 API 适合需要独立同库装配的可信集成：

```java
var processes = new PostgresDurableStore(dataSource);
var evidence = new PostgresDurableEvidenceStore(dataSource, trustedStorageDomain, 5);
var host = new DurableAgentHost(processes, evidence, deployments, inbox, inbox,
        Clock.systemUTC(), config -> {}, applicationArtifactSha256,
        DurableAgentPublication.ACCEPTED_PREFIX);
var admission = PostgresDurableAdmission.bind(host.engine());
var protocol = new PostgresDurableAgentProtocol(trustedScope, admission);

var receipt = protocol.submit(requestId, canonicalOriginalIntent, optionalSessionTarget, () -> {
    var prepared = host.agents().prepare(runId, exactDeployment, request);
    var nativeStart = host.agents().prepareNative(prepared);
    return new PostgresDurableAgentProtocol.PreparedAdmission(
            admission.prepare(nativeStart.runId(), nativeStart.definition(), nativeStart.input()),
            typedOriginalInput);
});
host.start();
```

协议借用实际受理 Store 及事务连接来源。连接包装、故障注入及资源配置必须应用于构造 Store 的 DataSource，不再传入第二个 DataSource。可信 Host 在调用底层协议前检查权限，普通授权客户端使用完整的 scoped 应用门面。

`trustedScope` 由已认证宿主固定，不取自模型输出或请求声称的租户。`canonicalOriginalIntent` 包含原请求语义、会话和固定 expected head；协议另行比较会话目标。请求 ID 在范围内唯一，同 ID 不同意图被拒绝。

事务外准备确切部署、不可变证据及 Process 注册。这可能留下未引用的不可变材料，但不调用模型或工具。事务内先锁 Session head 再锁 admission，原子保存原回执、可选 INPUT/head 以及原生 Run。

`PostgresDurableAdmission` 绑定真实 engine 和 Store，不暴露内部新 Run 记录。`stage(connection, prepared, true)` 参与调用方在同一物理数据库的显式事务，不提交、回滚、关闭连接、改变自动提交或执行业务代码。engine 操作门禁覆盖 prepare/stage，不覆盖调用者之后的提交，因此事务拥有者负责关闭时排空。CF 的不透明 Prepared 是绑定 engine 的事务参与值，Longo 的 `DurableAgentPreparedStart` 保存供校验的启动输入，两者都不是受理回执。

已受理同键重试先返回原回执，不解析当前别名、检查新 head 或重新准备。首次查询为空后如果其他请求赢得受理，即使自己的 head 检查或准备失败，高层也会用原命令查询赢家。补充查询失败时保留两次失败。已有回执不能绕过当前权限或目标校验。

提交确认丢失或唯一键竞争时，原事务结束后使用新连接查询回执，不重放准备或事务回调。`DurableAgentProtocolException.Failure.OUTCOME_UNKNOWN` 表示无法确定提交，不表示回滚；意图冲突返回 INTENT_CONFLICT。Managed Session 保留自己的 UNKNOWN 受理分类。`lookup` 和 `submit` 返回不变的原受理记录；`inspect` 和 `project` 返回当前投影状态。

同库模式自己投影 Session 记录，不绑定旧 Session 投影 Effect。`PostgresDurableAgentHistory` 从固定输入位置反向分页读取，核对结算、连续序号、输入偏移、摘要及消息因果关系。已保存的开放工具组完整保留；下一轮请求仅使用可复用的闭合前缀。缺失或损坏事实及不支持的 mutation schema 均拒绝。后缀同时受应用上限及本次 `maxInputMessages` 限制，包含指令和新输入。

`DurableAgentInvocationHistory` 将会话、固定位置及历史随初始 Frame 保存。运行时不重新读取当前 head。Frame schema 4 有 23 个必需属性：可选的 `invocationHistory`、`acceptedAt` 缺失时显式为 null，`interactions` 始终存在。会话调用保存历史和受理时间；直接调用可显式省略两者。嵌套位置、计数及准备引用也必须完整。旧 schema 4 省略 null 的字节不自动升级。保留准确历史制品，并核验准备内容及标识，不能仅凭格式通过判断。CompileFlow 将续接数据视为不透明值。同一个 Session 不得同时使用追加写入者和门禁写入者。

## 输入选择、接受执行与来源

原 `materialize:result` 回执和 Context/Child 接纳记录说明某个模型步骤已经选定了来源。它可能先于 CompileFlow 接纳装配结果，不证明模型请求已经发出。Child 接纳、Context 版本和相应额度依赖该选择；取消不会抹去已提交选择。

原生提交决定 Effect 的接纳和消费。Session 发布还要求已接纳终态记录及 Child ready/barrier 条件。每次新外部调用都检查当前权限、截止时间、取消及会话发布门禁。选择回执只允许读取原决定，不允许新派发。

Child 工具消息可能在后续步骤选择它之前已经成为接纳事实。复用历史或 Prefix Fork 前，先核对源 Run 是否有可复用的已发布或已结算前缀；没有这种前缀的活动 Run 拒绝复用。检查原 `child-collect-prepare`、`tool`、`tool:result` 回执、确切输入及完整 TOOL 消息。`adoption_ref` 不是来源核验的入口条件，存在时也须验证。复用还检查原子任务的当前读取权限、结算及关闭状态；新 Run 复用历史不补写旧任务的接纳。

参见 [PostgresChildSelections](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelections.java)、[来源测试](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelectionEvidenceTest.java)、[历史测试](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresForkHistoryTest.java)及 [Frame 测试](src/test/java/io/github/ohyusu/longo/durable/protocol/DurableAgentFrameTest.java)。

## 原生 Effect 观察

`PostgresSessionEffects` 使用 PostgreSQL Store 的 `observeEffects` 接口读取原 Run 及选定的工具 Effect 和尝试。一条 SQL 在原事务连接上取得同一快照；同一个连接上的多条 READ COMMITTED 查询不自动共享快照。

原生观察最多包含 4,096 个 Effect、65,536 次尝试及 64 MiB 输入；Longo 另外限制每个 Effect 的尝试数。Run 缺失、正在清理或超过上限时，拒绝不完整观察。只有原 Run 存在且筛选确实无匹配时，才返回空集合。保留当前尝试 token 供派发分类使用；结果回执不是结果接纳或消费的证明。这项一致性仅针对本次原生读取，不涵盖 Longo 回执读取及之后的会话投影。

参见 [PostgresSessionEffects](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffects.java) 和[原生观察测试](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffectsNativeObservationTest.java)。

## 投影、失败、停止和恢复

`DurableAgentEmissionSource` 比较经核验的执行前后 Frame，要求已有消息前缀不变，再产生独立完整的新消息、用量、阶段及结果记录。每条记录保存自己的正文，Frame 引用只用于追溯来源。投影不需要重新展开 Frame 才能取得正文。超出每 Turn 4 MiB 上限的记录必须明确处理，不静默截断。

`pendingProjection(limit)` 发现有新接纳记录或封存终态的 Run，随后用 `project(runId, batchSize)` 复制记录。它不执行 Process、模型或工具。多个投影者通过原 Session/admission 锁收敛。每页最多 256 项及约 4 MiB 载荷，JDBC 流式读取限制驻留内存。记录缺失、摘要或封存无效时不推进游标，也不释放门禁；因页大小未返回的项目留给后续读取。

投影先锁 Session head 再锁 admission，不写锁 CF Run。追加记录与游标推进一同提交。达到原生 `finalSequence` 时，最终追加、结算及门禁释放同事务提交。重试旧投影返回原结算，不向执行新 Run 的会话重复追加旧记录。FAILED 和 CANCELLED 也投影已接纳前缀，并保存实际终态，不编造助手回答或未执行证明。

NO_SESSION 不创建临时会话或写入门禁，但仍校验接纳前缀并记录游标和终态结算。它不证明订阅者已消费，也不生成最终聊天消息。

## 显式排队输入

`cfa_durable_submission` 记录尚未分配 Run 的已受理输入。PENDING 不创建 Run、不追加活动会话历史，也不产生模型或工具费用。APPLIED 表示输入已原子分配给 Run，不代表执行成功。

默认在应用输入时选择最新已结算历史，也可以指定固定 `historyHead`。首次受理固定定义、载荷、历史策略、到期时间及绝对业务截止。截止时间须在原 `maxDuration` 内，包含排队等待；重试不续期。

推进者在事务外准备快照，事务内重新核对会话空闲、FIFO 队首、历史 head、截止和原意图。受理、INPUT、Run 及 APPLIED 关联一起提交。推进、撤回和到期只有一个赢家。立即提交不能越过已有排队输入。

永久无效编码、已证实截断一个结算 Run 的固定历史位置均明确拒绝，即使历史预算为零也需检查位置。不支持的 schema、事实损坏或数据库失败不代表输入永久无效。历史部署暂时缺失可等恢复或原截止到期。

扫描器使用可丢弃内存游标轮转各会话及 Run，每轮固定输入序号和 PostgreSQL 受理时间上界。持续新请求或错误前缀不能永久饿死后续正常工作。游标丢失可重建，不授予执行权限。

## 后台任务和结果通知

`client.startBackground(parentRunId, stableLogicalCallId, statelessChildCommand, targetSessionId)` 原子提交独立原生 Run、原受理和交接关联，返回包含 `jobRef`（子 RunId）的后台任务。相同逻辑调用重试返回原任务，不同意图被拒绝。DETACHED 表示父任务完成或取消不会取消已受理的子任务；通过 scoped Run 控制停止子任务。

宿主显式授权该 API，它不会自动注册为工具。每个父 Run 最多受理 16 个后台子任务，子任务不能递归委托。每个子任务预算独立；工作区权限、凭据、账号总预算及资源互斥仍需应用检查。

NOTIFY_ONLY 在后台完成后为目标会话保存结果引用，实际正文从原 CF/Longo 结果读取。原生终态分支与 Agent 终止原因不同，Completed 不等于业务成功。通知不改写旧工具调用、不增加 USER 指令，也不自动启动模型。需要解释结果时，使用正常新 Turn 和经授权的材料访问。前台工具可以把已受理任务引用作为自己的完整结果。

通知在实际交付时取得序号；`notifications(sessionId, afterSequence, limit)` 按该序号读取。同一目标会话的通知串行提交，因此较早创建但较晚完成的任务不会漏掉。忙会话也可收到独立通知，无需改动规范历史。读取失败报告健康故障并轮转重试，不阻塞后续正常交付。`acknowledgeNotification(jobRef)` 确认已交付的通知，不等同任务终态或用户接纳，且不能先于交付。

## 保留与故障域

保留原受理、原生 Run/发布及会话记录，包括 NO_SESSION。原生发布需要确认后才能清理整个 Run；会话结算不发送该确认。当前没有统一释放协议，外部清理程序不得替 Longo 确认。受理外键只限制源 Run 的物理删除，不阻止之前的逻辑清理或部分记录删除。

| 记录 | 保留规则 |
|---|---|
| 原受理、Run/发布、会话事实 | 结算不释放整个 Run 的保留屏障 |
| 已消费原生 Effect 或 Wait | 可独立显式配置原生清理，不受发布确认、受理外键或暂停保护 |
| 业务回执、Prepared 及正文 | Longo 不自动清理；返回 CF 前保存原回执，读取业务结果优先使用它 |

CompileFlow 默认关闭自动清理。显式启用后，可清理已消费且没有待交付 Outbox 的操作。消费 Wait 时，在同一个原生 Turn 事务保存更新后的续接及后继输入。保留 Run 不意味着已清理 Wait 仍能重放回调、已清理 Effect 仍可查询。根据回调重试和诊断需求配置保留期限。需要的原 Longo 回执或引用材料缺失属于完整性错误，不表示外部操作未执行。

原生确认是可重建的清理提示，不是会话事实或永久幂等账本。容量、备份、恢复及历史制品保留由部署负责，投影成功不足以清理来源事实。

共享 Store 的 Host 必须使用兼容的证据/Inbox 域及所有可领取任务的历史部署解析器。按范围授权不能代替工作进程能力路由；不同信任域使用独立内核 Store。API 隔离范围内请求、会话、Run 的访问，不隔离数据库管理员，也不授予数据库凭据或自动升级兼容。

## 回归

`AtomicAdmissionProjectionConformanceTest` 在真实 PostgreSQL 上验证受理回滚、提交确认丢失、同键竞争与冲突、会话门禁、回执重放、投影回滚和损坏、NO_SESSION、SessionMutation、范围隔离、保留及编译/解释方式下的宿主重建。CompileFlow 的 `DurableEmissionStoreContract` 验证 PostgreSQL/MySQL 租约隔离、最终游标、停止优先级、保留和分页上限。

`ScopedHostConformanceTest` 使用独立空的 `LONGO_SCOPED_TEST_URL` 数据库，在 Worker 停止时验证当前权限及 Run 对 Wait 的归属。它不验证共享队列租户路由。

```sh
export LONGO_PROTOCOL_TEST_URL=jdbc:postgresql://127.0.0.1:53336/isolated_protocol_database
./mvnw -Pcompileflow-integration,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=AtomicAdmissionProjectionConformanceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

使用专用协议测试库，测试会故意删除或损坏自己创建的发布记录。不要与生产库或其他工作进程共享。

`SubmissionQueueConformanceTest`、`PostgresDurableAgentHistoryConformanceTest`、`PostgresDurableApplicationConformanceTest` 和 `BackgroundDeliveryConformanceTest` 覆盖队列竞争、固定历史、实际下一轮模型调用、应用重建、通知、预算和生命周期。应用测试使用独立 `LONGO_DURABLE_APPLICATION_TEST_URL` 数据库。按配对工作流执行所有必需数据库用例。
