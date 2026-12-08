# Longo Client

English | [简体中文](README.zh.md)

`AgentClient` provides asynchronous typed access to a configured, trusted HTTP Session authority. Its runtime dependencies are the API, Protocol and Protocol's declared `jackson-core` library. It does not load Core, Harness, CF, JDBC or the service implementation.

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

`Accepted` is returned after validating the receipt against the original fingerprint, scope, kind and target. `Rejected` requires a known error matrix and matching HTTP status from the configured authority. `AcceptanceUnconfirmed` retains the original lookup identity; it never means retrying with a new key is safe. Public value factories validate structure and cannot authenticate a declaration on their own.

Before sending, persist the original authority, authenticated actor, exact request, scope and key. The sample omits application storage. If the CREATE response is lost, use `client.creationCommand(original)`; if the SUBMIT response is lost, use `session.command(submitKey)`. Compare any found receipt with the retained intent. ABSENT_AT_READ means no receipt was found at that read, not that an in-flight request will never be admitted. Any retry uses the same request and key.

A handle borrows access to a Session. Closing the handle/client or cancelling a returned future detaches the local consumer; it does not cancel business work, close new work or seal commands. Those controls are separate explicit commands. Already admitted commands remain in effect. Look up any sent command whose admission is unconfirmed. Requests use current supplied credentials, bounded response bodies, no automatic redirects and no automatic command retries.

Observation methods return strict immutable values. Unknown required states or variants fail the read and do not change an earlier receipt. `SnapshotPageRef.first(snapshot, collection)` retains the manifest's complete fixed cut. `OutputCursor.first(turn)` and `EffectCursor.first(turn)` retain scope/revision/view identity; a later `observedAt` does not change that prefix. Advance cursors only through `next(page)`; opaque tokens are never decoded. `EventCursor.after(snapshot)` starts at the server-issued tail, and later pages retain coverage without assuming event sequence equals revision.

`PageReadLimits` specifies local receive limits. It does not request server-side page truncation: a larger server page fails locally without advancing the cursor. A response that exceeds the byte budget yields `BYTE_LIMIT`. A complete page that exceeds the item budget yields `ITEM_LIMIT`. Content requires an explicit `ContentReadOptions` byte bound and a `PublicMaterialRef`; the client checks exact schema, kind, digest and declared length when present. Resource locators are not fetched implicitly.

### Continuing event reads after a client restart

Start with `EventCursor.after(snapshot)`. Persist its Session scope and ID, view reference, opaque token and optional through-sequence together, associated with the original authority. After processing a page, save the fields from `cursor.next(page)`. Commit the processed events and the new position together when your storage supports transactions. If a crash can leave the previous position in storage, make your consumer tolerate replay.

Reopen the client against that authority and use the saved fields directly. Preserve an empty through-sequence from a snapshot tail and a present zero from an observed page.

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

The server checks current read permission and token validity on each read. A `CURSOR_EXPIRED`, `CURSOR_GAP` or `VIEW_CHANGED` error lets the consumer explicitly rebuild from a fresh snapshot and account for the missing coverage.

## Updating Session limits

A newly created Session must declare `Capability.SESSION_UPDATES` and a positive `limits.session.maxSessionUpdates` allowance. Inspect the creation scope's offered `capabilities` and the accepted CREATE receipt's immutable effective profile; `profile.value().supports(Capability.SESSION_UPDATES)` reads that validated declaration. Its actions, guarantees and material formats form one exact derived closure. The current `cfa.effective-profile/1` schema describes the encoding; optional features are explicit typed capabilities. An offer grants no current authorization or capacity reservation. A Session retains its original CREATE declaration, including the absence of update support.

Local hosts select an update allowance through the named builder. Omitting `maxSessionUpdates` leaves this capability disabled:

```java
HarnessAgent agent = HarnessAgent.builder(definition, harness)
        .runnerOptions(runnerOptions)
        .maxSessionUpdates(16)
        .build();
SessionAccess access = agent.sessionAccess();
// CREATE through access; its newly admitted typed Sessions have an allowance of 16 updates.
```

For Managed assembly, the trusted host explicitly supplies `EffectiveProfile.withSessionUpdates(baseProfile, 16)` as the new Session profile in `SessionContractSettings`. This does not grant production qualification, alter an existing Session or change its Release/binding. HTTP authentication must separately grant `SessionPrincipal.Permission.UPDATE_SESSION`; GET configuration uses `READ`. A `SUBMIT` permission alone does not authorize UPDATE.

The four supported fields are actual per-Turn limits:

| Field | Meaning |
| --- | --- |
| `maxProviderTurns` | Maximum provider turns in the admitted Turn. |
| `maxToolCalls` | Maximum tool calls in that Turn; zero is allowed. |
| `maxOutputCharacters` | The Turn's output-character budget. |
| `maxInputMessages` | Maximum messages in each actual provider request, including system, selected history, current input and subsequent assistant/tool/steer messages. |

CREATE freezes the full original limits as both the initial configuration and the ceiling. An update may reduce a supported field or restore it up to that original ceiling. Omitting a field preserves its current value; JSON `null` is invalid. `resetFields` explicitly restores named fields to their CREATE values. It cannot contain duplicates, unknown names or a field also being set. An empty change is invalid. Duration, deadlines, instructions, model/tool selection and Release changes are outside this update contract.

With an already created `SessionHandle session`, the same Java calls work through Local Direct access or `AgentClient`. The snippets omit application storage. Before sending each command, persist its authority, authenticated actor, Session reference, key and exact request together so you can recover that command after a process restart.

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

The example uses `io.github.ohyusu.longo.api.session.*`, `io.github.ohyusu.longo.api.content.MessageContent` and the corresponding `java.util` types. Host setup additionally uses Harness and profile types; remote clients do not need those runtime modules. Handle `Rejected` and `AcceptanceUnconfirmed` as described above. On a lost UPDATE reply, recover with `session.command(updateKey)` or replay the **same request and key**; a current configuration GET cannot identify which command caused it. If a known CAS conflict requires a revised request, use a new key for that new intent.

To reset tool calls after reading the current revision:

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

`expectedRevision` refers to the **configuration** revision, initially zero, rather than the Session read-cut revision. Each accepted new UPDATE key advances the configuration revision, even if the requested value is already current. Concurrent updates with the same expected revision cannot both be admitted. Replaying an admitted key returns its original receipt without advancing the revision or consuming another update allowance; current authorization is still checked.

HTTP equivalents use the exact Session scope from its `SessionRef`, a current business token and the original command key. Substitute `BASE`, `SESSION_ID`, `SESSION_SCOPE`, `TOKEN` and `UPDATE_KEY`; the example PATCH assumes configuration revision zero:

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

Numeric wire fields are decimal **strings**. A reset body is, for example, `{"expectedRevision":"1","resetFields":["maxToolCalls"]}`, sent with a new key after confirming revision one. GET returns `apiVersion`, `readCut`, the full `configuration` and its `configurationRef`. UPDATE acceptance returns the ordinary immutable command receipt with kind `UPDATE_SESSION` and result type `SESSION_UPDATED`; the result contains the configuration and its digest.

The adoption boundary is **SUBMIT admission after UPDATE admission**. If Turn B was queued before the update, it keeps its original limits even if it starts afterward. Turn C admitted afterward adopts the new configuration, including its original digest and full limits. UPDATE itself starts no Turn/Run and calls no model or tool. Existing executions and their historical observations are not rewritten. GET configuration does not allocate an explicit Session snapshot.

`closeNewWork` prevents new SUBMIT commands but still permits UPDATE under its normal CAS and allowance checks. `sealCommands` rejects a new UPDATE key. Either boundary preserves recovery of already admitted keys under current authorization. Exhausting the independent update allowance does not consume reserved cancel/close/seal command slots. Closing a borrowed handle is only local detachment.

Configuration behavior must be verified against the current Client and authority, including queued-Turn adoption, original-key replay, limits and retained Run material. Deployment and cross-process recovery have separate gates.

The independently compiled consumer and actual PG/service restart tests are documented in [MANAGED_SERVICE.md](../../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.md). The older `SessionClient` remains an internal preview compatibility surface; use `AgentClient` for typed consumption. Managed approval/response, original-key response lookup and adopted READ/WRITE effect projections are implemented and exercised by the recorded consumers. Effects coverage remains PARTIAL: empty pages never prove absence of business effects. Full production/profile qualification remains separate from this implemented client path.

## Required child work

The original profile must explicitly declare `Capability.CHILD_SESSIONS`, with positive lifetime `maxChildSessions` and `maxChildGoals` limits. Its validated action closure includes `SUBMIT_CHILD` and `SETTLE_CHILD_WORK`. The parent capability is independent of Session updates, Turn pause controls and publication. Concrete child bindings and the target's configuration and budget contract remain mandatory; an unavailable target configuration does not authorize child submission or rewrite an accepted parent command. `SessionHandle.submitChild(parentTurn, request, key)`, `childWork(originalWorkCommand)` and `settleChildWork(parentTurn, request, key)` use the same typed API through Direct access and `AgentClient`. The child target is a Host-approved `ChildTargetRef`; its descriptor is not a permission grant. A new child command uses `ChildDestination.NewSession`; a follow-up supplies the original link command and exact expected goal revision.

Retain the parent scope, original command key and complete intent before sending. Parent admission does not establish remote creation, submission, completion or source adoption: inspect the returned original child-work command separately. `childWork` uses its assigned command ID, not the idempotency key. Settlement explicitly disposes of unresolved work and does not prove physical cancellation or successful adoption. Commands are sent once; response loss retains the original lookup. A stale or unrelated receipt/read fails association checks.

A profile that does not declare child work cannot acquire it from a different Session, an advertised offer or a changed Host configuration. Unsupported commands return a known `REQUIRED_GUARANTEE_UNSUPPORTED` rejection; unsupported observations use read-error semantics. The remote client still requires only API, Protocol and Jackson Core.


## Management authority

`ManagementClient` is an independent management entry point. Supply explicit management credentials and the expected management domain/actor; business Session credentials do not grant this authority. It has the same API/Protocol/Jackson Core dependency boundary as `AgentClient`.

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

The example additionally imports `api.management.*` and `api.wire.CommandIntentInput.{IntentActor,ActorKind}`. `policy()` and `replacePolicy(update, key)` preserve the original publication policy v1 contract. `executionEligibility(releaseRef)` reads the independent domain-wide execution revision; `NOT_REVOKED` is not a qualification, permission or review grant. Revocation is permanent for the exact Release and cannot undo prior result adoption or prove that external work physically stopped. Publication rollback cannot restore a revoked Release's execution eligibility.

`dependencies(releaseRef)` performs a bounded GET of `/v1/management/releases/{digest}/dependencies` and returns the existing typed `ReleaseDependencies` observation. It validates the exact configured domain and requested Release, sends no body or command key, and obtains fresh management credentials for each read. Identity mismatch or malformed replies fail with `ReadFailure.Reason.INVALID_REPLY`; bounded transport failures and valid authority errors retain the existing read failure semantics. A failed read never becomes zero counters.

The source database snapshot and local service sample have separate observation times and are not atomic. `SOURCE_DATABASE_ONLY`, zero counters and `NOT_EVALUATED` do not establish global absence, recovery support, retirement/deletion permission or deployment qualification. This read neither retries work nor changes admission or execution eligibility.

`command(String originalKey)` needs only the retained key and the configured original domain/actor. `command(LookupRef)` additionally checks the known intent and operation kind. Both return the original receipt union, never current policy as a replacement. The old policy receipt record and bytes remain v1; execution revocation uses a closed v2 receipt. `ManagementCodec.readReceipt` deliberately refuses a v2 receipt; union consumers use `readCommandReceipt`. All management error codes use the single current `compileflow-agent.management-error/v1` schema; error codes retain their distinct admission-knowledge constraints. Unknown required versions, codes, mismatched identities, media or status cannot establish acceptance or rejection.

Commands are sent once. A command reply can be `Accepted`, a validated `Rejected` for this attempt, or `Unconfirmed`; do not replace an uncertain original key. A failed lookup raises `ReadFailure` rather than fabricating `NotObserved`. Every request obtains current credentials. Closing this client or cancelling its returned future only detaches the caller and does not cancel admitted work. The `/v1/management` route family is independent of each body schema version.
