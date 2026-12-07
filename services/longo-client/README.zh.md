# Longo Client

[English](README.md) | 简体中文

`AgentClient` 提供对已配置可信 HTTP Session authority 的异步类型化访问。其 runtime 依赖是 API、Protocol 及 Protocol 声明的 `jackson-core` library。不加载 Core、Harness、CF、JDBC 或 service 实现。

```java
try (AgentClient client = AgentClient.open(ClientOptions.of(
        URI.create("https://agents.example.com"), credentials::currentToken,
        "company-issuer", "stable-user-id", ClientOptions.ActorKind.HUMAN,
        Duration.ofSeconds(10), 4_194_304, 16_777_216))) {
    ParentScopeView parent = client.creationScope().toCompletableFuture().join();
    ParentScopeRef scope = ParentScopeRef.of(parent.scope());
    CommandKey createKey = CommandKey.of(UUID.randomUUID().toString());
    CommandLookupRef original = client.creationLookup(scope, createKey);
    // Persist original before sending; reuse it for lookup if the reply is lost.
    CommandReply<CommandReceipt.SessionCreated> reply = client.createSession(
        scope, CreateSessionRequest.defaults(), createKey).toCompletableFuture().join();
    if (reply instanceof CommandReply.Accepted<CommandReceipt.SessionCreated> accepted) {
        try (SessionHandle session = client.session(accepted.result().sessionRef())) {
            CommandKey submitKey = CommandKey.of(UUID.randomUUID().toString());
            // Retain session.ref() and submitKey before sending this command as well.
            CommandReply<CommandReceipt.TurnAccepted> submitted = session.submit(
                SubmitRequest.text("Look up my order"), submitKey).toCompletableFuture().join();
            // Accepted means a stored receipt, not completed execution or effects.
        }
    }
}
```

验证 receipt 与原 fingerprint、scope、kind 和 target 匹配后返回 `Accepted`。`Rejected` 要求已知 error matrix，以及来自所配置 authority 的匹配 HTTP status。`AcceptanceUnconfirmed` 保留原 lookup identity；绝不意味着可以安全地换新 key 重试。公开 value factory 验证结构，不能自行认证声明。

handle 借用 Session 访问。关闭 handle/client 或取消返回 future 只解除本地消费者连接，不取消业务工作、不关闭新工作、不封存命令。这些控制是独立显式命令。已发出的命令继续执行。请求使用当前提供的 credential、有界响应 body、无自动 redirect 和无自动命令 retry。

观察方法返回严格不可变值。未知必需 state 或 variant 使读取失败，不改变先前 receipt。`SnapshotPageRef.first(snapshot, collection)` 保留 manifest 完整固定 cut。`OutputCursor.first(turn)` 与 `EffectCursor.first(turn)` 保留 scope/revision/view identity；后来 `observedAt` 不改变此前缀。只通过 `next(page)` 推进 cursor，不解码 opaque token。`EventCursor.after(snapshot)` 从 server 签发的 tail 开始，后续 page 保留 coverage，不假定 event sequence 等于 revision。

`PageReadLimits` 指定本地接收上限，不请求服务端 page truncation：server page 较大时本地失败，不推进 cursor。Content 要求显式 `ContentReadOptions` 字节上限和 `PublicMaterialRef`；client 检查精确 schema、kind、digest 及存在时的声明长度。不隐式获取 resource locator。

### Client 重启后继续读取事件

从 `EventCursor.after(snapshot)` 开始。将其 Session scope 和 ID、view reference、opaque token 和可选 through-sequence 一起持久化，关联原 authority。处理一页后，保存 `cursor.next(page)` 的字段。若存储支持事务，将已处理 event 和新位置一起提交。若 crash 可能使旧位置保留，消费者必须容忍 replay。

重新连接该 authority 打开 client，直接使用保存字段。保留 snapshot tail 的空 through-sequence 和已观察 page 的存在值零。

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

server 在每次读取时检查当前 read permission 与 token 有效性。`CURSOR_EXPIRED`、`CURSOR_GAP` 或 `VIEW_CHANGED` 错误允许消费者显式从新 snapshot 重建，并处理缺失 coverage。

## 更新 Session 限制

新建 Session 必须声明 `Capability.SESSION_UPDATES` 和正数 `limits.session.maxSessionUpdates` 额度。检查 creation scope 的 offered `capabilities` 及已接纳 CREATE receipt 的不可变 effective profile；`profile.value().supports(Capability.SESSION_UPDATES)` 读取该经验证声明。其 action、guarantee 和 material format 组成一个精确派生闭包。当前 `cfa.effective-profile/1` schema 描述编码；可选 feature 是显式 typed capability。offer 不授予当前权限或 capacity reservation。Session 保留原 CREATE 声明，包括没有 update support 的事实。

Local Host 通过具名 builder 选择 update 额度。省略 `maxSessionUpdates` 则保持禁用：

```java
HarnessAgent agent = HarnessAgent.builder(definition, harness)
        .runnerOptions(runnerOptions)
        .maxSessionUpdates(16)
        .build();
SessionAccess access = agent.sessionAccess();
// CREATE through access; its newly admitted typed Sessions have an allowance of 16 updates.
```

Managed assembly 中，可信 Host 显式提供 `EffectiveProfile.withSessionUpdates(baseProfile, 16)` 作为 `SessionContractSettings` 的新 Session Profile。这不授予生产资格，不修改现有 Session，也不改变其 Release/binding。HTTP authentication 必须另行授予 `SessionPrincipal.Permission.UPDATE_SESSION`；GET configuration 使用 `READ`。单有 `SUBMIT` 权限不授权 UPDATE。

四个受支持字段是实际逐 Turn 限制：

| 字段 | 含义 |
| --- | --- |
| `maxProviderTurns` | 已接纳 Turn 中最大 provider turn 数。 |
| `maxToolCalls` | 该 Turn 最大 tool call 数，允许零。 |
| `maxOutputCharacters` | 该 Turn 输出字符预算。 |
| `maxInputMessages` | 每个实际 provider request 最大消息数，包括 system、选定 history、当前输入及后继 assistant/tool/steer 消息。 |

CREATE 冻结完整原 limits，既作为初始 configuration，也作为上限。update 可以降低受支持字段，或恢复至原上限。省略字段保留当前值；JSON `null` 非法。`resetFields` 显式将具名字段恢复为 CREATE 值，不得包含重复项、未知名称或同时设置的字段。空 change 非法。duration、deadline、instruction、model/tool 选择及 Release 修改不在该 update 合同内。

使用已创建的 `SessionHandle session` 时，相同 Java 调用可通过 Local Direct 或 `AgentClient` 工作。代码片段省略应用存储。发送每个命令前将其 authority、已认证 actor、Session reference、key 和精确请求一起持久化，便于进程重启后恢复该命令。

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

示例使用 `io.github.ohyusu.longo.api.session.*`、`io.github.ohyusu.longo.api.content.MessageContent` 及对应 `java.util` 类型。Host setup 另用 Harness 和 profile 类型；remote client 不需要这些 runtime module。按上述方式处理 `Rejected` 与 `AcceptanceUnconfirmed`。UPDATE reply 丢失后，通过 `session.command(updateKey)` 恢复，或 replay **相同请求和 key**；当前 configuration GET 无法确定哪个命令产生它。已知 CAS conflict 要求修订请求时，为新 intent 使用新 key。

读取当前 revision 后重置 tool call：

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

`expectedRevision` 指 **configuration** revision（初始为零），而非 Session read-cut revision。每个新接纳 UPDATE key 推进 configuration revision，即使请求值已是当前值。相同 expected revision 的并发 update 不能同时接纳。Replay 已接纳 key 返回原 receipt，不推进 revision 或消耗另一 update 额度；仍检查当前授权。

HTTP 等价方式使用其 `SessionRef` 的精确 Session scope、当前 business token 和原 command key。替换 `BASE`、`SESSION_ID`、`SESSION_SCOPE`、`TOKEN`、`UPDATE_KEY`；示例 PATCH 假定 configuration revision 为零：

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

数值 wire field 是十进制**字符串**。例如 reset body 为 `{"expectedRevision":"1","resetFields":["maxToolCalls"]}`，在确认 revision 为一后使用新 key 发送。GET 返回 `apiVersion`、`readCut`、完整 `configuration` 及其 `configurationRef`。UPDATE acceptance 返回普通不可变 command receipt，kind 为 `UPDATE_SESSION`，result type 为 `SESSION_UPDATED`；result 含 configuration 及其 digest。

adoption 边界是 **UPDATE 接纳后的 SUBMIT 接纳**。Turn B 若在 update 前排队，即使随后才开始也保留其原 limits。此后接纳的 Turn C 采用新 configuration，包括其原 digest 和完整 limits。UPDATE 本身不启动 Turn/Run，不调用 model 或 tool。不改写既有执行及历史观察。GET configuration 不分配显式 Session snapshot。

`closeNewWork` 阻止新 SUBMIT，但仍允许满足正常 CAS 与额度检查的 UPDATE。`sealCommands` 拒绝新 UPDATE key。两个边界都在当前授权下保留已接纳 key 的恢复。独立 update 额度耗尽不消耗预留 cancel/close/seal command slot。关闭借用 handle 仅本地 detach。

configuration 行为必须针对当前 Client 与 authority 验证，包括 queued-Turn adoption、原 key replay、limits 及保留 Run material。部署及跨进程恢复有独立门禁。

独立编译消费者和真实 PG/service restart 测试记录于 [MANAGED_SERVICE.zh.md](../../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.zh.md)。较旧 `SessionClient` 仍为内部 Preview compatibility surface；typed consumption 使用 `AgentClient`。Managed approval/response、原 key response lookup 和已采纳 READ/WRITE effect projection 已实现，并由记录的 consumer 验证。Effects coverage 仍为 PARTIAL：空 page 永不证明没有业务 effect。完整生产/Profile 资格独立于此已实现的 client 路径。

## 必需 Child work

原 profile 必须显式声明 `Capability.CHILD_SESSIONS`，具有正数生命周期 `maxChildSessions` 及 `maxChildGoals` 限制。其经验证 action closure 包含 `SUBMIT_CHILD` 与 `SETTLE_CHILD_WORK`。parent capability 独立于 Session update、Turn pause control 与 publication。具体 child binding 及 target configuration/budget 合同仍为必需；target configuration 不可用不授权 child submission，也不改写已接纳 parent command。`SessionHandle.submitChild(parentTurn, request, key)`、`childWork(originalWorkCommand)` 和 `settleChildWork(parentTurn, request, key)` 通过 Direct 与 `AgentClient` 使用相同 typed API。child target 是 Host-approved `ChildTargetRef`；其 descriptor 不构成 permission grant。新 child command 使用 `ChildDestination.NewSession`；follow-up 提供原 link command 与精确 expected goal revision。

发送前保留 parent scope、原 command key 和完整 intent。parent admission 不建立远端 creation、submission、completion 或 source adoption：单独检查返回的原 child-work command。`childWork` 使用已分配 command ID，而非 idempotency key。settlement 显式处置未结算 work，不证明物理 cancellation 或成功 adoption。命令发送一次；response loss 保留原 lookup。陈旧或无关 receipt/read 不通过 association 检查。

未声明 child work 的 profile 不能从另一 Session、已公告 offer 或变化的 Host configuration 获得它。不支持命令返回已知 `REQUIRED_GUARANTEE_UNSUPPORTED` rejection；不支持 observation 使用 read-error semantics。remote client 仍只需 API、Protocol、Jackson Core。

## Management authority

`ManagementClient` 是独立 management 入口。提供显式 management credential 与预期 management domain/actor；业务 Session credential 不授予该 authority。它与 `AgentClient` 具有相同 API/Protocol/Jackson Core 依赖边界。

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

示例另导入 `api.management.*` 及 `api.wire.CommandIntentInput.{IntentActor,ActorKind}`。`policy()` 和 `replacePolicy(update, key)` 保留原 publication policy v1 合同。`executionEligibility(releaseRef)` 读取独立域级 execution revision；`NOT_REVOKED` 不代表 qualification、permission 或 review grant。撤销对精确 Release 永久有效，不撤销先前 result adoption，也不证明外部工作已物理停止。Publication rollback 不能恢复已撤销 Release 的 execution eligibility。

`dependencies(releaseRef)` 执行有界 GET `/v1/management/releases/{digest}/dependencies`，返回既有 typed `ReleaseDependencies` observation。验证精确配置 domain 与请求 Release，不发送 body 或 command key，每次读取获取新 management credential。identity mismatch 或 malformed reply 以 `ReadFailure.Reason.INVALID_REPLY` 失败；有界 transport failure 和有效 authority error 保留既有 read failure semantics。失败读取绝不变成零计数。

source database snapshot 与 local service sample 有独立 observation time，非原子。`SOURCE_DATABASE_ONLY`、零计数和 `NOT_EVALUATED` 不建立全局不存在、recovery support、retirement/deletion permission 或 deployment qualification。此读取既不重试 work，也不改变 admission 或 execution eligibility。

`command(String originalKey)` 只需保留的 key 和已配置原 domain/actor。`command(LookupRef)` 还检查已知 intent 与 operation kind。两者返回原 receipt union，永不以当前 policy 替代。旧 policy receipt record 与字节仍为 v1；execution revocation 使用封闭 v2 receipt。`ManagementCodec.readReceipt` 有意拒绝 v2 receipt；union consumer 使用 `readCommandReceipt`。全部 management error code 使用唯一当前 `compileflow-agent.management-error/v1` schema；各 error code 保留不同 admission-knowledge 约束。未知必需版本、code、身份不匹配、media 或 status 均不能建立 acceptance 或 rejection。

命令发送一次。command reply 可为 `Accepted`、本次 attempt 经验证的 `Rejected` 或 `Unconfirmed`；不要替换不确定原 key。lookup 失败抛出 `ReadFailure`，不编造 `NotObserved`。每次请求获取当前 credential。关闭此 client 或取消其返回 future 仅 detach caller，不取消已接纳 work。`/v1/management` route family 独立于每个 body schema version。
