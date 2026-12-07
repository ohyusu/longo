# 同 PostgreSQL 原子受理与 Session 投影

[English](SAME_POSTGRESQL_PROFILE.md) | 简体中文

这是部署时显式选择的持久 Session profile。Session authority 与 CF Store 共享 PostgreSQL
事务边界；应用按所需持久性选择该 profile，装配时明确唯一的 Session 写入 authority。

## 最小内核边界

CF 是唯一的执行权威，负责 Run、接受 Turn、Effect、Wait、停止和封口。CF 的 publication
仅保存有界 opaque `(schema, payload, digest)`、递增 sequence 和终态 `finalSequence`。
只有成功获得当前 Run lease 的 Turn 能把候选事实与 continuation 在同一事务提交。
Effect 的观察回执、已完成调用和 Agent 原始证据均不能单独成为 accepted fact。

Agent 的核心会话事实是 Session head、原始 admission 与不可变 Session fact。
显式排队另有 submission；后台表只保存来源关联和实际通知义务，不保存第二份执行状态。
一个未 release 的 admission 就是该 Session 的写入门禁；不再建立独立执行状态机。
`SessionMutation` 是另一个幂等命名空间，只在门禁空闲时追加明确的编辑/核实事实，
不覆盖旧消息或旧 accepted fact。

## 部署与装配

先安装两个 classpath 路径中的全部 migrations，分别使用原有的两个 Flyway history：
`db/compileflow-durable/postgres/migration` 和 `db/longo/durable`。
当前 Longo durable 的 `V1__evidence.sql` 一次建立模型记账、原子受理与投影、排队输入、
后台交接和固定执行域的完整初始 schema。Schema 由显式部署命令安装。

官方入口是 `PostgresDurableAgentApplication`：一个借用的 DataSource 同时装配 CF Store、
evidence、加密 Inbox、输入受理、历史读取、投影、排队推进和结果通知。它负责这些扫描器
和 native Host 的启动、关闭及故障健康，不要求企业再写任务恢复循环。

```java
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;

try (var app = new PostgresDurableAgentApplication(dataSource, authenticatedScope,
        persistentAesKeyBytes, historicalDefinitions, applicationArtifactSha256)) {
    var client = app.scoped(currentAccess);
    var command = new DurableAgentCommand(requestId, exactBindingDigest, request,
            sessionId, null, absoluteBusinessDeadline);
    var receipt = client.submit(command); // 同事务保存回执、INPUT 和 CF Run
    app.start();                         // 已提交 Run 由 CF Worker 发现并推进
    // HTTP ACK 丢失时重放同一 command，返回同一个 receipt / RunId。
}
```

`submit` 默认 busy reject；Worker 暂时无空闲不需要额外队列，因为 CF Run 已保存执行义务。
只有会话正忙或产品明确选择延后确定上下文时，才调用 `client.enqueue(command, expiresAt)`。
`requestId`、消息 ID、消息正文、预算、定义摘要、目标及历史策略都属于原始意图，重试原样保留。
不要重新调用会生成随机消息 ID 的 `AgentRequest.text()` 来重建同一个请求。
命令、受理回执、排队状态、后台任务和通知使用 `durable.admission` 中的 Longo 类型，
不要求应用把 PostgreSQL 实现的嵌套类型作为自己的领域数据。

`definitionDigest` 必须是准确 `DurableAgentBindingIdentity`，不是当前配置别名。每个 Host 必须
解析该执行数据库所有保留 Run/输入的历史定义。官方装配要求专用数据库、`public` schema、
一个固定 scope 和持久 32-byte AES key；构造验证并固定 scope/key fingerprint，拒绝混用
其他 scope、其他密钥或没有 Longo admission 的 native Run。多个同域 Host 可共同工作。
DataSource 必须借出空闲的 auto-commit 连接；不要使用参与外部事务的包装器。
连接获取、连接和 socket 超时由 Host 配置。构造不启动 Worker；`start()` 才获取工作。
`stop()` 可重启；`close()` 终止自建资源并拒绝新的高层受理，查询到的持久事实仍由数据库保留。

装配根保持角色与资源所有权明确：Application 通过 native Host 的实际 engine 绑定 PostgreSQL
admission 门面，不重新传入另一份 Store；请求客户端由 `app.scoped(currentAccess)` 绑定当前权限。
Inbox 的 delivery 与 interaction-maintenance 分别授权和传入，装饰 delivery 不隐式获得或丢失维护能力。
采用 model-attempt accounting 时，模型生成入口与 accepted-evidence 读取角色绑定同一个 modelId 和
冻结 policy，应用在两个入口保留当前授权与路由，不能绕过装饰器直接读取底层证据。
Application 负责关闭自建扫描器和 Host；Host 拥有 native engine 生命周期，借用者不单独关闭它。
DataSource、Store、历史定义来源与外部模型、工具资源仍由应用拥有并管理。

可直接启动的示例和显式初始化命令见
[Managed 参考包](../../../examples/longo-example-managed/README.zh.md)；
Session Web 产品使用[固定 Managed 安装入口](../../../packaging/managed/README.zh.md)。
以下低层 API 保留给需要组合额外同库业务事务的可信集成，并非企业必须自行拼装的路径：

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

`protocol` 只借用 `admission` 的 Store 和事务连接来源，不再接收第二个 DataSource。
连接包装、故障注入与资源配置必须放在创建该 Store/Admission 的真实 DataSource 上。
低层 `protocol` 属于可信 Host：调用前由 Host 完成当前权限校验。需要完整授权 facade 时使用
`PostgresDurableAgentApplication.scoped(currentAccess)`，不构造部分可用的 Scoped 实例。

`trustedScope` 由认证 Host 固定绑定，不从模型输出、metadata 或请求自称的 tenant 取得。
`canonicalOriginalIntent` 必须覆盖原始请求语义、Session 与固定 expectedHead；协议额外独立比较
Session target。请求幂等键在 scope 内唯一，同键异意图拒绝。

准确 deployment、不可变证据与 Process 注册在事务前准备；这可能留下可核实的未引用不可变
对象，但不会调用模型或工具。事务内按 Session head → admission 的顺序加锁，原子写入
原始回执、可选的 INPUT/head 和 native CF Run。官方 `PostgresDurableAdmission` 绑定实际 engine
及其 PostgreSQL Store，准备值只公开 RunId，不向 Longo 暴露 `Store.NewRun` 或默认 engine 实现。
`stage(connection, prepared, true)` 只参加调用方事务，不 commit、rollback、关闭连接、改变
自动提交模式或派发业务代码。调用方必须使用同一物理数据库的显式事务连接。
准备完成不代表受理成功，也不永久固定恢复资源；只有提交得到确认或持久化回执解析成功后才算受理。
engine 的操作门禁覆盖 prepare/stage，不覆盖调用方随后拥有的 commit；应用关闭排空由事务拥有者负责。
这里的 CF opaque `Prepared` 是绑定当前 engine 的事务参与值，不能当作持久受理凭据。
Longo `DurableAgentPreparedStart` 则保留应用需要验证的冻结输入；两者均不代表事务已经提交。

同键重试先返回原 admission，之后不再解析可变 alias、检查新 head 或重新 prepare。
首次查询为空后发生竞争时，高层仍用原始命令解析赢家，候选 head 或准备失败不能覆盖已经提交的回执。
补充查询失败时返回查询故障并保留原失败，不能误报确定未受理；当前授权拒绝不会被赢家回执绕过。
低层调用者显式提供的 Session target 继续受独立校验。
未知提交/丢 ACK 与唯一键竞争只在原事务结束后通过新连接查询原回执，不重放 prepare 或事务 callback。
低层协议通过 `DurableAgentProtocolException.Failure.OUTCOME_UNKNOWN` 保留无法确认的提交结果；
查询为空或失败不证明原事务回滚，同键异意图仍明确返回 `INTENT_CONFLICT`。Managed Session
内部继续使用其 authority 的 UNKNOWN 分类，高层 application 的原回执补偿保持不变。
`lookup`/`submit` 返回不随 settle 改变的原 admission；`inspect`/`project` 返回当前投影状态。
原始受理存在并不绕过 Host 的当前访问授权或准确恢复工件校验。

同 PostgreSQL profile 的 deployment 不绑定旧 Session projection Effect；Session 内容由本协议
投影。官方 `PostgresDurableAgentHistory` 按固定 input horizon 反向读取有界事实页，核验 Run 结算、
连续 sequence、输入 offset、摘要和消息因果关系。开放 tool-call 组仍完整保留在 canonical facts，
下一轮模型视图只采用合法闭合前缀，不伪造工具结果。未知 mutation schema、缺失事实和损坏摘要
失败关闭。消息后缀同时受应用上限和本次请求 `maxInputMessages`（包含 system 和新输入）约束。

历史是本轮调用事实：`DurableAgentInvocationHistory` 把会话 ID、固定位置与历史消息随初始
frame 固定；运行时使用该快照，不重新读取当前 head。当前 Longo 只写入和读取一个 canonical
frame 格式（`DurableAgentFrame.SCHEMA_VERSION = 4`）。23 个字段均须显式出现，未知或退役版本
直接拒绝；可选的 `invocationHistory`、`acceptedAt` 使用显式 null，`interactions` 始终存在。
Session invocation 必须同时保留历史快照和原受理时间；直接调用可显式不带两者。嵌套的历史
位置、初始历史消息数、交互计数和准备引用也必须完整，遗漏不能默认补零。这是全新部署的完整
格式；旧普通 schema 4 曾省略 null 字段，这些旧字节也不会自动补齐，历史 Run 恢复须保留原准确
工件。格式校验不替代原 preparation 的内容引用和身份核验。CF 只处理 opaque continuation。
应用不能同时对同一 Session 使用 append writer 和 gate writer。

## 输入选择、接受执行与来源

`materialize:result` 的原始回执与 Context／Child adoption 共同记录一次不可变的输入选择：
原来源已通过本次资格检查，被原样选入一个确定的 provider Step。它可以早于 CF 接受该
materialize 结果，也不证明 Provider 已收到请求。`ChildWorkResponse.Adoption`、Context revision
和相应配额依赖这项选择事实；取消后保留原选择，不回退为“从未选择”。

CF 接受 continuation、消费 Effect 结果以及保存 accepted fact 仍由 CF 自身的提交决定。
Session 成功发布另外要求已接受的终态事实及 Child ready／barrier；每次新的外部调用仍检查当前
权限、期限、取消和原 Session 发布门禁。已有选择回执只允许重读原决定，不能授权新的派发。
无需为这三个不同的事实增加第二套执行状态、Step emission 或通用提交回调。

完整 Child TOOL 消息可能已经进入已接受事实，而后继 Step 尚未选定。历史复用与 Prefix Fork
首先要求来源 Run 具有可复用的已发布或已结算完整前缀；活动 Run 尚无该前缀时直接拒绝。
通过该门禁的历史仍须从原 `child-collect-prepare`、`tool`／`tool:result` 回执、精确输入及完整 TOOL 消息验证来源，
不能以 `adoption_ref` 是否存在作为来源入口。已有 adoption 证明继续校验；复用时还要检查原
Child target 的当前读取权限与 settlement／closure。其他 Run 复用历史不为旧 work 补写 adoption。

源码与回归边界见 [PostgresChildSelections](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelections.java)、
[来源证据测试](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelectionEvidenceTest.java)、
[历史闭合测试](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresForkHistoryTest.java) 及
[frame 合同测试](src/test/java/io/github/ohyusu/longo/durable/protocol/DurableAgentFrameTest.java)。

## 原生 Effect 观察

`PostgresSessionEffects` 通过第一方 PostgreSQL Store 的 `observeEffects` 窄接口读取原 Run、
所选 Tool Effects 及 attempts。调用复用原事务连接，在一条 SQL 的 statement snapshot 中取得
完整有界集合；同一连接上的多次 READ COMMITTED 查询不被视为同一快照。

该观察最多含 4096 个 Effects、65536 个 attempts 和 64 MiB 输入；Longo 另限制单个 Effect 的
attempts 数量。超过边界、Run 缺失或正被清理均拒绝返回部分证据。只在原 Run 存在且本次筛选
确实为空时返回空集合。证据保留参与派发分类的 current attempt token；普通结果回执不被提升为
已应用或已消费的证明。该一致性只覆盖这次原生观察，不把此前 Longo 回执读取或后续 Session 投影
宣称为同一全局快照。

消费与分类测试见 [PostgresSessionEffects](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffects.java)
和 [原生观察测试](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffectsNativeObservationTest.java)。

## 投影、失败、停止和恢复

`DurableAgentEmissionSource` 读取已验证的前后 Agent frame，要求消息前缀不可改写，生成
自包含的新增消息、usage、phase/outcome fact。正文随 fact 保存，frame ref 仅作来源线索；
重建投影不依赖额外展开正文。超出单 Turn 4 MiB 的事实必须显式处理，不能静默截断。

`pendingProjection(limit)` 在当前 scope 内发现有新 accepted prefix 或已封口的 Run。
应用可在启动、通知后或定期执行此只读发现，并调用 `project(runId, batchSize)`；该循环
只复制事实，不运行 Process 或调用 Provider/Tool。多个投影者通过原 Session/admission 锁收敛。
每次读取最多 256 项、总正文约 4 MiB；JDBC 流式读取限制驻留量。遗漏、错误摘要和无效 seal
失败关闭，不推进 cursor 或释放 gate；分页未返回的下一项仍留给下次读取。

投影使用 Session head → admission 锁顺序，不写锁 CF Run。追加事实和推进 cursor 同一事务；
到达 native `finalSequence` 后，最后追加、settlement 和 release 同一事务提交。
旧投影者重试返回原 settlement，不会给已开始新 Run 的 Session 追加旧内容。
`FAILED`/`CANCELLED` 同样投影最后已接受的 prefix 后收敛，终态写在 settlement；
不伪造 Agent Stopped、助手回答或 Effect 未执行证明。

`NO_SESSION` 不创建临时 Session 或 gate，但仍验证 accepted prefix、记录 cursor 和终态
settlement。它不宣称订阅者已消费，也不构造聊天最终消息。

## 显式排队输入

`cfa_durable_submission` 表示已经接受、尚未绑定 Run 的输入义务。PENDING 不创建 Run、
不追加活动 Session 的 canonical head，也不消费 Provider/Tool 费用。它不是 CF 运行队列。
回执的 APPLIED 表示已原子绑定某个 Run，不代表执行成功。

默认读取 apply 时最新已结算历史，也可以指定固定 `historyHead`。定义 digest、原始 payload、
历史策略、expiresAt 和绝对业务 deadline 在首次受理固定。官方首版采用端到端时限：
`deadline` 必须在首次受理的 `maxDuration` 范围内，排队等待也消耗这段时间；重试不续期。
queue expiry 和执行截止都是持久事实，不用内存 timer 决定已过期输入还能否执行。

Promoter 在事务外准备固定快照，事务内重新校验 Session 空闲、FIFO 首项、head、期限及原始意图，
再一起写 admission、INPUT、CF Run 和 APPLIED 关联。并发 promoter、withdraw、expiry 只有一个赢家。
立即 submit 不绕过已经排队的输入。永久无效的编码，以及可由不可变结算事实证明切开已结算 Run 的
固定 `historyHead`，有明确 REJECTED；历史消息预算为零也须通过位置边界校验。未知 schema、事实损坏
和数据库故障不归类为永久无效输入；临时缺少历史部署保留等待，直到恢复或原期限到达。
跨 Session 和 projection 的扫描采用可丢弃内存游标轮转。每轮分别固定输入序号上界和 PostgreSQL
受理时间上界，持续新增输入或 Run 不会无限延长当前轮，临时故障恢复后的旧项也能再次被访问。
一个坏前缀不会让后面的健康会话永久饥饿。这些游标不授予执行权，丢失后从头扫描即可。

## 后台任务和结果通知

`client.startBackground(parentRunId, stableLogicalCallId, statelessChildCommand, targetSessionId)`
同事务提交独立 CF Run、原始 admission 和交接关联，成功后才返回 `jobRef`（就是 child RunId）。
同一逻辑调用重试先返回原 jobRef；不同意图拒绝。父 Run 结束或取消不级联取消已接受子 Run，
这是明确的 DETACHED 合同。需要停止子任务时通过正常 scoped Run control 操作。

该入口是 Host 显式授权的能力，不自动注册为模型可调用工具。每个父 Run 最多接受 16 个后台子任务，
后台子任务不能递归委托。每个子任务都有独立显式预算；这不等于总账户额度预留，也不继承父任务的
工作区写权。工作区、凭据、账户预算和其他资源的 owner 仍必须落实自己的授权与互斥。

首版选择 NOTIFY_ONLY：后台完成后保存目标 Session 的结果引用通知，查询原 CF/Longo 结果得到正文。
通知携带 native terminal variant 和独立的 Agent termination，`Completed` variant 不冒充业务成功。
通知不回填旧 tool-call、不直接成为 USER 指令、不自动触发额外模型调用。用户需要讲解时，通过
正常输入发起新轮次，应用按可信能力读取对应结果。前台工具调用该入口时应把 jobRef 作为完整工具结果
闭合当前组；任务执行与交付均不依赖该前台观察者继续存活。

`notifications(sessionId, afterSequence, limit)` 的游标在结果实际交付时分配，同目标交付串行提交，
保证先创建后完成的任务不会被游标漏掉。目标 Session 正忙也可收到独立通知，不改变 canonical head。
结果读取失败会暴露健康故障并轮转重试，不堵塞后面的健康交付。`acknowledgeNotification(jobRef)`
是显式已读确认，不能在交付之前确认；任务终态、通知交付、用户确认是不同事实。

## 保留与故障域

本版本完整保留原 admission、native Run/publication 和 Session facts，包括 NO_SESSION。
受理时要求原生 publication acknowledgement，投影 settle 不发送这项 retention acknowledgement；
未确认状态是整 Run 清理的前置屏障。本 profile 尚未提供统一释放协议，外部清理程序不得代发确认。
Agent admission 的外键只约束源 Run 的物理删除：原生清理可以先设置 purging 标记并分批删除事实，
因此不能把外键当成阻止逻辑清理或保证完整恢复的保留机制。

保留整个 Run 与保留已消费的执行记录是两件事：

| 事实 | 当前保留与恢复规则 |
| --- | --- |
| 原 admission、Run/publication、Session facts | 保留原身份与发布事实；settle 不释放原生整 Run 保留屏障 |
| 已消费的 native Effect / Wait | 可由显式配置或手动调用的原生 retention 独立清理，不受 publication acknowledgement、admission 外键或执行暂停保护 |
| Longo 业务 receipt、Prepared 与正文 | 本模块不自动清理；正常 Tool 先保留原 receipt，再返回给 CF，后续业务事实读取优先使用已保留的 receipt |

CF 默认不启用自动 retention。显式启用后，occurrence 清理只处理已消费且没有待交付 Outbox 的记录。
Wait 结果被消费时，同一原生 Turn 事务会保存更新后的 continuation；已生成的后继 Effect 输入也在该事务保存。
即使 Run 仍被保留，已清理的 Wait 也不能继续提供回调同值重放，原生 Effect 行查询也不再返回已清理的记录。
回调重试窗口和诊断保留期应据此配置。已确认结果重放所需的 Longo 原 receipt 或其引用正文缺失属于完整性问题，
不能据此推断业务未执行或重新派发。

通用 CF acknowledgement 是外层策略可重建的 GC hint，不是 Session 原始事实或永久幂等账本。
部署层负责容量规划、备份、恢复与历史工件保留；不能仅凭 projection 成功清理源事实。

共享 CF Store 的可信 Host 仍必须共享兼容的 evidence/Inbox domain 和准确 deployment resolver。
每个 worker 必须能够解析该 Store 中所有可领取 Run 的历史 deployment 和证据；按 scope 绑定的
facade 只提供访问授权，不能替代共享队列的能力路由。不同信任域使用独立内核存储域。
scope-owned API 提供请求/Session/Run 访问隔离，不把底层数据库凭据授予不可信租户，也不承诺
对数据库管理员的隔离或自动数据库升级兼容。

## 回归

`AtomicAdmissionProjectionConformanceTest` 使用真实 PostgreSQL 与当前配对 CF 工件，覆盖
受理中途回滚、丢提交 ACK、同键竞争、同键异意图、门禁、原回执回放、批量投影回滚、缺项/损坏、
NO_SESSION、SessionMutation、跨 scope、保留，以及 compiled/interpreted Agent 新 Host 执行与投影。
CF 的 `DurableEmissionStoreContract` 对 PostgreSQL/MySQL 共享验证 lease fencing、最后 cursor、
停止抢先、保留和页面正文预算。
`ScopedHostConformanceTest` 使用完整官方装配、独立的 `LONGO_SCOPED_TEST_URL` 空库，
在 worker 关闭时验证当前授权与 Run-bound Wait 归属；测试会清理该专库。
它不构成多租户 worker 路由的验证。历史工件与证据的可解析范围由 Host 装配和部署保证。

```sh
export LONGO_PROTOCOL_TEST_URL=jdbc:postgresql://127.0.0.1:53336/isolated_protocol_database
./mvnw -Pcompileflow-integration,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=AtomicAdmissionProjectionConformanceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

该 URL 必须指向本次测试专用数据库。测例会对自己创建的 publication 注入删除和摘要损坏，
不能复用生产或其他工作者的数据库。

新增真实 PG 验证分别由 `SubmissionQueueConformanceTest`、
`PostgresDurableAgentHistoryConformanceTest`、`PostgresDurableApplicationConformanceTest`
和 `BackgroundDeliveryConformanceTest`
覆盖排队竞争、固定历史、真实下一轮调用、重建应用、通知顺序、预算、执行域和生命周期。
官方 application suite 使用独立 `LONGO_DURABLE_APPLICATION_TEST_URL`，不能与故障注入的多 scope
低层协议 suite 共用数据库；完整配对脚本必须同时启用这些真实数据库测试。
