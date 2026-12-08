# Longo Client

[English](README.md) | 简体中文

`AgentClient` 提供访问可信 HTTP Session 服务的异步类型化接口。运行时只需要 API、Protocol 及 Protocol 声明的 jackson-core，不加载 Core、Harness、CompileFlow、JDBC 或服务端实现。

```java
try (AgentClient client = AgentClient.open(ClientOptions.of(
        URI.create("https://agents.example.com"), credentials::currentToken,
        "company-issuer", "stable-user-id", ClientOptions.ActorKind.HUMAN,
        Duration.ofSeconds(10), 4_194_304, 16_777_216))) {
    ParentScopeView parent = client.creationScope().toCompletableFuture().join();
    ParentScopeRef scope = ParentScopeRef.of(parent.scope());
    CommandKey createKey = CommandKey.of(UUID.randomUUID().toString());
    CommandLookupRef original = client.creationLookup(scope, createKey);
    CreateSessionRequest createRequest = CreateSessionRequest.defaults();
    // Persist authority, actor, original and createRequest before sending.
    CommandReply<CommandReceipt.SessionCreated> reply = client.createSession(
        scope, createRequest, createKey).toCompletableFuture().join();
    if (reply instanceof CommandReply.Accepted<CommandReceipt.SessionCreated> accepted) {
        try (SessionHandle session = client.session(accepted.result().sessionRef())) {
            CommandKey submitKey = CommandKey.of(UUID.randomUUID().toString());
            SubmitRequest input = SubmitRequest.text("Look up my order");
            // Persist authority, actor, session.ref(), submitKey and input.
            CommandReply<CommandReceipt.TurnAccepted> submitted =
                session.submit(input, submitKey).toCompletableFuture().join();
            // Accepted means a stored receipt, not completed execution or effects.
        }
    }
}
```

发送前保存原服务地址、认证主体、请求内容、范围和命令键。示例省略应用自身的持久化实现；实际应用需要在网络请求前完成保存。

客户端将命令响应分为三类：

- `Accepted`：原回执已通过指纹、范围、类型及目标检查，表示命令已受理，不代表执行结束或业务操作成功。
- `Rejected`：配置的可信服务返回匹配错误类型和 HTTP 状态的明确拒绝。
- `AcceptanceUnconfirmed`：无法确认是否受理。保留原查询标识，不换新键重试。

CREATE 响应丢失时使用 `client.creationCommand(original)`，SUBMIT 响应丢失时使用 `session.command(submitKey)`。找到回执后与保存的原请求核对；ABSENT_AT_READ 只表示本次查询未发现回执，不证明原请求永远不会被受理。需要重试时保持原请求及键不变。构造公开类型只能验证结构，不会自行认证声明。

会话句柄借用原 Session 的访问权限。关闭句柄或客户端、取消等待的 Future 只解除本地连接，不会取消已受理的任务、关闭新任务入口或封存命令。这些操作都有独立命令。已发送但未确认的请求仍须查询原回执。每次请求使用当前凭据，限制响应体大小，不自动重定向或重试命令。

观察方法返回不可变的类型化结果，未知必需状态或变体会使读取失败，不改变原命令回执。`SnapshotPageRef.first(snapshot, collection)` 保留快照中的完整固定读取位置。`OutputCursor.first(turn)`、`EffectCursor.first(turn)` 保留范围、版本及视图标识；后来 observedAt 不会改变原前缀。只使用 `next(page)` 推进游标，不解析不透明 token。`EventCursor.after(snapshot)` 从服务签发的末尾位置开始，后续分页保留覆盖信息，事件序号不等于版本号。

`PageReadLimits` 是本地接收限制，不会要求服务端截短分页。响应超过字节上限时返回 `BYTE_LIMIT`。整页字节数在上限内、条目数超限时返回 `ITEM_LIMIT`。两种情况下都可以保留原游标。读取材料必须提供 `PublicMaterialRef` 和 `ContentReadOptions` 字节上限；客户端检查 schema、类型、摘要及声明长度（如有），不自动访问资源地址。

### Client 重启后继续读取事件

从 `EventCursor.after(snapshot)` 开始，将会话范围和 ID、视图引用、不透明 token、可选 through-sequence 与原服务身份一同保存。处理完一页后保存 `cursor.next(page)`。如果应用存储支持事务，将事件处理和位置更新在同一事务提交；否则处理逻辑须容忍崩溃后重复读取。

重启后连接原服务，使用保存的字段恢复游标。注意保留快照末尾 through-sequence 缺失的状态，不将它与已观察到的零混淆。

```java
SessionRef sessionRef = SessionRef.of(savedScope, savedSessionId);
try (SessionHandle session = client.session(sessionRef)) {
    EventCursor cursor = EventCursor.restore(sessionRef, savedViewRef, savedToken, savedThroughSequence);
    EventPage page = session.events(cursor, PageReadLimits.maximum()).toCompletableFuture().join();
    EventCursor next = cursor.next(page);
    // Persist next.sessionRef(), next.viewRef(), next.token() and next.throughSequence()
    // together with the application changes made for page.events().
}
```

服务端每次读取均检查当前权限及 token 有效性。遇到 CURSOR_EXPIRED、CURSOR_GAP 或 VIEW_CHANGED 时，客户端可以明确从新快照建立游标，并处理缺失覆盖，不应假装原分页可以继续。

## 更新 Session 限制

新建会话必须明确声明 `Capability.SESSION_UPDATES` 且 `limits.session.maxSessionUpdates` 大于零。先检查创建范围提供的能力，再核对已接纳 CREATE 回执中的固定 Profile。`profile.value().supports(Capability.SESSION_UPDATES)` 读取已验证的声明；相关动作、保证及材料格式由能力派生。当前 `cfa.effective-profile/1` 是编码版本，可选功能用类型化能力表示。Offer 不授予权限或预留容量，已有会话保留创建时的声明，包括不支持更新的状态。

Local Host 使用 builder 配置会话更新次数，省略 maxSessionUpdates 表示禁用：

```java
HarnessAgent agent = HarnessAgent.builder(definition, harness)
        .runnerOptions(runnerOptions)
        .maxSessionUpdates(16)
        .build();
SessionAccess access = agent.sessionAccess();
// CREATE through access; its newly admitted typed Sessions have an allowance of 16 updates.
```

Managed 宿主将 `EffectiveProfile.withSessionUpdates(baseProfile, 16)` 作为 `SessionContractSettings` 的新会话 Profile。它不修改已有会话、Release 或绑定，也不授予生产资格。HTTP 认证还须授予 UPDATE_SESSION，GET configuration 需要 READ，只有 SUBMIT 权限不能更新配置。

可修改的四项是实际执行限制：

| 字段 | 含义 |
|---|---|
| `maxProviderTurns` | 单个 Turn 的最大模型调用轮次 |
| `maxToolCalls` | 单个 Turn 的工具调用次数，允许零 |
| `maxOutputCharacters` | 单个 Turn 的输出字符预算 |
| `maxInputMessages` | 每次实际模型请求的最大消息数，包括 system、历史、输入和后续 assistant/tool/steer 消息 |

CREATE 固定完整初始限制，同时作为最高可恢复额度。UPDATE 可以降低这些字段，或恢复到原上限。省略字段保持当前值；JSON null 非法。`resetFields` 显式恢复指定字段至 CREATE 值，不能重复、包含未知名称或与正在设置的字段重叠。空修改非法。运行时长、截止时间、指令、模型、工具及 Release 不在此更新契约内。

以下使用已创建的 `SessionHandle session`。Direct 与 AgentClient 使用相同 Java 接口，省略应用存储代码。每次发送命令前保存服务、认证主体、会话引用、键和原请求。

```java
SessionConfiguration before = session.configuration().toCompletableFuture().join().configuration();
UpdateSessionRequest change = new UpdateSessionRequest(
        before.revision(), OptionalLong.empty(), OptionalLong.of(0),
        OptionalLong.empty(), OptionalLong.empty(), Set.of());
CommandKey updateKey = CommandKey.of(UUID.randomUUID().toString());
// Persist session.ref(), updateKey and this exact request before sending.
CommandReply<CommandReceipt.SessionUpdated> reply =
        session.updateSession(change, updateKey).toCompletableFuture().join();
if (reply instanceof CommandReply.Accepted<CommandReceipt.SessionUpdated> accepted) {
    SessionConfiguration applied = accepted.result().configuration();
    // Optional guard: reject this SUBMIT if another update intervened.
    SubmitRequest input = SubmitRequest.of(
            List.of(MessageContent.text("Answer without calling tools")),
            Optional.empty(), Optional.empty(), OptionalLong.of(applied.revision()), Optional.empty());
    CommandKey submitKey = CommandKey.of(UUID.randomUUID().toString());
    // Persist session.ref(), submitKey and input before sending.
    CommandReply<CommandReceipt.TurnAccepted> submitReply =
            session.submit(input, submitKey).toCompletableFuture().join();
}
```

示例导入 `io.github.ohyusu.longo.api.session.*`、`io.github.ohyusu.longo.api.content.MessageContent` 及相应 java.util 类型。宿主装配另需 Harness 和 Profile 类型，远程客户端不依赖这些运行时模块。按前述规则处理 Rejected 和 AcceptanceUnconfirmed。UPDATE 响应丢失时查询 `session.command(updateKey)`，或使用**同一请求及键**重试；读取当前 configuration 不能证明是哪个命令修改了它。明确 CAS 冲突后若需修改请求，使用新键标识新意图。

读取当前版本后恢复工具调用次数：

```java
SessionConfiguration current = session.configuration().toCompletableFuture().join().configuration();
UpdateSessionRequest reset = new UpdateSessionRequest(
        current.revision(), OptionalLong.empty(), OptionalLong.empty(),
        OptionalLong.empty(), OptionalLong.empty(), Set.of(UpdateSessionRequest.Field.MAX_TOOL_CALLS));
CommandKey resetKey = CommandKey.of(UUID.randomUUID().toString());
// Persist session.ref(), resetKey and reset before sending.
CommandReply<CommandReceipt.SessionUpdated> resetReply =
        session.updateSession(reset, resetKey).toCompletableFuture().join();
```

expectedRevision 是 configuration 版本（初始为零），不是会话读取位置版本。每个新受理 UPDATE 键推进配置版本，即使设置值与当前相同。相同 expected revision 的并发更新不能同时受理。重放已受理键返回原回执，不推进版本或消耗额外更新额度，仍检查当前权限。

HTTP 等价调用使用 SessionRef 中的范围、当前业务 token 和原命令键。替换 BASE、SESSION_ID、SESSION_SCOPE、TOKEN、UPDATE_KEY；示例 PATCH 假定配置版本为零：

```sh
curl --fail-with-body "$BASE/v1/sessions/$SESSION_ID/configuration" \
  -H "Authorization: Bearer $TOKEN" -H "CFA-Command-Scope: $SESSION_SCOPE"

curl --fail-with-body -X PATCH "$BASE/v1/sessions/$SESSION_ID/configuration" \
  -H "Authorization: Bearer $TOKEN" -H "CFA-Command-Scope: $SESSION_SCOPE" \
  -H "Idempotency-Key: $UPDATE_KEY" -H 'Content-Type: application/json' \
  --data '{"expectedRevision":"0","maxToolCalls":"0"}'

# Original-key recovery; this returns the original command observation, not current configuration.
curl --fail-with-body "$BASE/v1/sessions/$SESSION_ID/commands" \
  -H "Authorization: Bearer $TOKEN" -H "CFA-Command-Scope: $SESSION_SCOPE" \
  -H "Idempotency-Key: $UPDATE_KEY"
```

数值协议字段使用十进制字符串。例如确认版本为一后，以新键提交 `{"expectedRevision":"1","resetFields":["maxToolCalls"]}`。GET 返回 apiVersion、readCut、完整 configuration 及 configurationRef。UPDATE 回执的 kind 为 UPDATE_SESSION，结果类型为 SESSION_UPDATED，包含配置及摘要。

新配置只对 UPDATE 受理之后接纳的 SUBMIT 生效。Turn B 已在更新前排队，即使稍后执行，仍使用原限制；更新后受理的 Turn C 使用新配置、摘要及完整限制。UPDATE 本身不创建 Turn/Run 或调用模型、工具，不改写已有执行和历史观察。GET configuration 不占用显式快照名额。

closeNewWork 拒绝新 SUBMIT，但仍允许满足 CAS 和额度要求的 UPDATE。sealCommands 拒绝新 UPDATE 键。两者均在当前权限下允许恢复原已受理键。更新次数耗尽不消耗预留取消、关闭及封存名额。关闭借用句柄只解除本地连接。

实际验证需覆盖排队 Turn 的配置选择、原键重放、上限及保留的 Run 材料。独立客户端及 PostgreSQL/服务重启测试见[Managed 消费者测试](../../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.zh.md)。使用 AgentClient 接入类型化接口，旧 SessionClient 是内部预览兼容接口。Managed 支持审批及原响应键查询，以及已接纳 READ/WRITE Effect 投影；覆盖仍为 PARTIAL，空页不能证明业务没有发生。生产部署及跨进程恢复需要各自验证。

## 必需 Child work

父会话的原 Profile 必须声明 `Capability.CHILD_SESSIONS`，且生命周期 maxChildSessions、maxChildGoals 为正数；动作集合包含 SUBMIT_CHILD、SETTLE_CHILD_WORK。该能力独立于会话更新、暂停及发布。子任务绑定、目标配置和预算必须存在；目标配置不可用时不能提交，也不改写已有父命令。

Direct 和 AgentClient 共用 `SessionHandle.submitChild(parentTurn, request, key)`、`childWork(originalWorkCommand)`、`settleChildWork(parentTurn, request, key)`。目标使用 Host 批准的 ChildTargetRef，但描述本身不是权限。新建子任务使用 ChildDestination.NewSession；追加目标使用原关联命令及准确的 expected goal revision。

发送前保留父范围、原命令键及完整意图。父命令受理不代表远端创建、提交、完成或结果被采纳；应独立查询原子任务命令。childWork 使用已分配命令 ID，不是幂等键。settlement 明确处置未结算任务，不证明物理取消或结果成功接纳。响应丢失时查询原键，过时或不相关回执和读取不能通过关联检查。

未声明子任务能力的会话不能通过其他会话、Offer 或宿主配置变化取得它。不支持的命令返回已知 REQUIRED_GUARANTEE_UNSUPPORTED；不支持的观察返回读取错误。远程客户端仍只需要 API、Protocol 及 Jackson Core。

## Management authority

ManagementClient 是独立管理入口，需提供明确管理凭据、预期管理域及操作者。业务 Session 凭据不能授权管理操作。依赖范围与 AgentClient 相同。

```java
IntentActor actor = new IntentActor("company-issuer", "operator", ActorKind.HUMAN);
try (ManagementClient management = ManagementClient.open(new ManagementClient.Options(
        URI.create("https://agents.example.com"), managementCredentials::currentToken,
        "production-domain", actor, Duration.ofSeconds(10), 262_144))) {
    ReleaseExecutionEligibility state = management.executionEligibility(releaseRef)
            .toCompletableFuture().join();
    ReleaseExecutionRevocationRequest request =
            new ReleaseExecutionRevocationRequest(state.executionRevision(), releaseRef);
    String key = UUID.randomUUID().toString();
    ManagementClient.LookupRef original = management.revocationLookup(request, key);
    // Retain original and the exact request before sending.
    ManagementClient.Reply<ReleaseExecutionRevocationReceipt> reply =
            management.revokeExecution(request, key).toCompletableFuture().join();
    if (reply instanceof ManagementClient.Unconfirmed<?> uncertain) {
        ManagementClient.Lookup observed = management.command(uncertain.lookupRef())
                .toCompletableFuture().join();
        // Found retains the original receipt; NotObserved is only an observation of absence.
    }
}
```

示例另导入 api.management.*、api.wire.CommandIntentInput.IntentActor 和 ActorKind。`policy()` 及 `replacePolicy(update, key)` 使用原 publication policy v1 契约。`executionEligibility(releaseRef)` 读取独立域级执行版本。NOT_REVOKED 不授予资格、权限或审查结论。对确切 Release 的撤销永久有效，不撤回先前已接纳结果，也不证明外部操作停止；回滚发布策略不能恢复已撤销 Release。

`dependencies(releaseRef)` 通过有上限的 GET /v1/management/releases/{digest}/dependencies 返回类型化 ReleaseDependencies。检查配置域及请求的 Release，不发送正文或命令键，每次读取使用当前管理凭据。标识不匹配或响应格式非法时返回 ReadFailure.Reason.INVALID_REPLY；传输错误和服务端明确读取错误保留各自分类，读取失败不返回零计数。

源数据库快照和本地服务采样各自有观察时间，并非原子读取。SOURCE_DATABASE_ONLY、零计数、NOT_EVALUATED 不证明全局不存在依赖、支持恢复、允许退役删除或获得部署资格。该读取不重试工作，也不改变受理或执行资格。

`command(String originalKey)` 需要保存的原键及原管理域、操作者。`command(LookupRef)` 另检查已知意图和操作类型。两者返回原命令回执，不用当前策略代替。旧策略回执及原字节保持 v1，执行撤销使用封闭的 v2 回执。ManagementCodec.readReceipt 拒绝 v2；读取多种回执使用 readCommandReceipt。管理错误共用 `compileflow-agent.management-error/v1`，各错误码的受理含义不同。未知必需版本、错误码、身份不符、媒体或状态不匹配均不能确立受理或拒绝。

每次命令调用只发送一次，响应分为 Accepted、本次已明确拒绝的 Rejected 或 Unconfirmed。不要给未知结果换新键。查询失败抛出 ReadFailure，不伪造 NotObserved。每次请求使用当前凭据；关闭客户端或取消 Future 只解除本地连接，不取消已接纳工作。/v1/management 路由版本独立于各正文 schema 版本。
