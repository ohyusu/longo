# Same-PostgreSQL atomic admission and Session projection

English | [简体中文](SAME_POSTGRESQL_PROFILE.zh.md)

This durable Session profile is explicitly selected at deployment. Session authority and CF Store share a PostgreSQL transaction boundary. Applications choose this profile according to durability needs and explicitly identify the sole Session write authority during assembly.

## Minimal kernel boundary

CF is the sole execution authority, responsible for Run, accepted Turn, Effect, Wait, stop and sealing. CF publication retains only bounded opaque `(schema, payload, digest)`, increasing sequence and terminal `finalSequence`.
Only a Turn successfully acquiring the current Run lease can commit candidate facts and continuation in the same transaction. Effect observation receipts, completed calls and original Agent evidence cannot independently become accepted facts.

Core Agent Session facts are Session head, original admission and immutable Session facts.
Explicit queues additionally have submission; background tables retain only source correlations and actual notification obligations, not a second execution state.
An unreleased admission is the Session write gate; no separate execution state machine is introduced.
`SessionMutation` is another idempotency namespace. It appends explicit edit/reconciliation facts only when the gate is idle and never overwrites old messages or accepted facts.

## Deployment and assembly

First install all migrations from both classpath locations using the existing separate Flyway histories: `db/compileflow-durable/postgres/migration` and `db/longo/durable`.
Current Longo durable `V1__evidence.sql` establishes the complete initial schema for model accounting, atomic admission/projection, queued input, background handoff and fixed execution domain. An explicit deployment command installs schemas.

The first-party entry point is `PostgresDurableAgentApplication`. One borrowed DataSource assembles CF Store, evidence, encrypted Inbox, input admission, history reads, projection, queue promotion and result notifications. The application owns startup, shutdown and fault health of these scanners and native Host; enterprises need not implement another work recovery loop.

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

`submit` rejects busy Sessions by default. Temporarily unavailable Worker capacity requires no additional queue because CF Run already retains the execution obligation.
Only when the Session is busy or the product explicitly defers context selection, call `client.enqueue(command, expiresAt)`.
`requestId`, message ID, message content, budget, definition digest, target and history policy are original intent; retain them unchanged on retry.
Do not reconstruct the same request by calling `AgentRequest.text()` again, which generates a random message ID.
Commands, admission receipts, queue state, background tasks and notifications use Longo types in `durable.admission`; applications need not adopt nested PostgreSQL implementation types as domain data.

`definitionDigest` must identify exact `DurableAgentBindingIdentity`, not a mutable configuration alias. Every Host must resolve historical definitions for all retained Runs/inputs in its execution database. First-party assembly requires a dedicated database, `public` schema, one fixed scope and persistent 32-byte AES key. Construction validates and pins scope/key fingerprint and rejects mixing scopes, keys or native Runs lacking Longo admission. Multiple Hosts in the same domain can cooperate.
DataSource must lend idle auto-commit connections; do not use wrappers participating in external transactions.
Host configures acquisition, connection and socket timeouts. Construction does not start Workers; `start()` acquires work.
`stop()` is restartable; `close()` terminates owned resources and rejects new high-level admissions, while the database retains durable facts.

The composition root keeps roles and resource ownership explicit: Application binds the PostgreSQL admission facade through the native Host's actual engine, without receiving another Store. Request clients bind current permissions through `app.scoped(currentAccess)`.
Inbox delivery and interaction-maintenance are independently authorized and supplied; decorating delivery neither implicitly gains nor loses maintenance.
With model-attempt accounting, generation and accepted-evidence read roles bind the same modelId and frozen policy. Application preserves current authorization and routing at both entries; it cannot bypass decorators to read underlying evidence directly.
Application closes its own scanners and Host. Host owns native engine lifecycle; borrowers do not close it separately.
DataSource, Store, historical definition source, external models and Tools remain application-owned.

For a runnable example and explicit initialization commands see the [Managed reference package](../../../examples/longo-example-managed/README.md). The Session Web product uses the [fixed Managed installation entry](../../../packaging/managed/README.md).
The lower-level API below is retained for trusted integrations combining additional same-database business transactions; enterprises need not assemble it themselves:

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

`protocol` only borrows admission's Store and transaction connection source; it takes no second DataSource.
Connection wrappers, fault injection and resource configuration must apply to the actual DataSource used to construct that Store/Admission.
Low-level `protocol` belongs to trusted Host, which checks current authorization before calling. For the complete authorization facade use `PostgresDurableAgentApplication.scoped(currentAccess)`, not a partially usable Scoped instance.

`trustedScope` is fixed by authenticated Host, not obtained from model output, metadata or a self-declared request tenant.
`canonicalOriginalIntent` must cover original request semantics, Session and fixed expectedHead. The protocol separately compares Session target. Request idempotency keys are unique within scope; same-key different intent is rejected.

Exact deployment, immutable evidence and Process registration are prepared before the transaction. This may leave verifiable unreferenced immutable objects but does not call models or Tools. Within the transaction acquire locks in Session head → admission order and atomically write original receipt, optional INPUT/head and native CF Run. First-party `PostgresDurableAdmission` binds the actual engine and its PostgreSQL Store; preparation exposes only RunId to Longo, not `Store.NewRun` or default engine implementation.
`stage(connection, prepared, true)` only participates in the caller transaction; it does not commit, roll back, close the connection, change auto-commit or dispatch business code. The caller must use an explicit transaction connection to the same physical database.
Completed preparation does not establish admission or permanently pin recovery resources. Admission requires confirmed commit or successful persistent receipt resolution.
The engine operation gate covers prepare/stage, not the subsequent caller-owned commit; the transaction owner manages shutdown drain.
The CF opaque `Prepared` here is a transaction-participation value bound to the current engine, not a durable admission credential.
Longo `DurableAgentPreparedStart` retains frozen inputs required for application verification; neither represents committed transaction.

Same-key retry returns the original admission first, without resolving mutable alias, checking new head or preparing again.
If a race occurs after the first empty lookup, high-level resolution still uses the original command to find the winner; candidate-head or preparation failure cannot override a committed receipt.
A failed supplemental lookup reports lookup failure while retaining the original failure, never definite nonadmission. Current authorization denial cannot be bypassed by a winning receipt.
Session targets explicitly supplied by low-level callers remain independently validated.
Unknown commit/lost ACK and unique-key races query original receipt over a new connection only after the original transaction ends; neither prepare nor transaction callback is replayed.
Low-level protocol preserves uncertain commit through `DurableAgentProtocolException.Failure.OUTCOME_UNKNOWN`. Empty or failed lookup does not prove rollback; same-key different intent still explicitly returns `INTENT_CONFLICT`. Managed Session internally retains its authority's UNKNOWN classification; high-level application compensation through original receipt remains unchanged.
`lookup`/`submit` return original admission unchanged by settlement; `inspect`/`project` return current projection state.
Original admission existence does not bypass current Host access authorization or exact recovery-artifact verification.

Same-PostgreSQL deployments do not bind old Session projection Effects; this protocol projects Session content. First-party `PostgresDurableAgentHistory` reads bounded fact pages backwards at a fixed input horizon, validating Run settlement, contiguous sequence, input offsets, digests and message causality. Open tool-call groups remain complete in canonical facts. The next model view adopts only valid closed prefixes and never fabricates Tool results. Unknown mutation schema, missing facts and corrupt digests fail closed. Message suffixes are bounded by both application limit and this request's `maxInputMessages` (including system and new input).

History is an invocation fact of this Turn: `DurableAgentInvocationHistory` freezes Session ID, fixed position and history messages in the initial frame. Runtime uses this snapshot without rereading current head. Current Longo reads/writes one canonical frame format only (`DurableAgentFrame.SCHEMA_VERSION = 4`). All 23 fields must explicitly appear; unknown or retired versions reject. Optional `invocationHistory` and `acceptedAt` use explicit null; `interactions` always exists.
Session invocations must retain both history snapshot and original admission time; direct invocations may explicitly omit both. Nested history position, initial history message count, interaction count and preparation reference must also be complete; omissions do not default to zero. This is the complete fresh-deployment format. Earlier ordinary schema 4 omitted null fields; those old bytes are not automatically filled, and historical Run recovery requires original exact artifacts. Format validation does not replace original preparation content-reference and identity verification. CF processes opaque continuation only.
Applications cannot use both append writer and gate writer for the same Session.

## Input selection, accepted execution and provenance

Original `materialize:result` receipt and Context/Child adoption together record an immutable input selection: the original source passed this qualification check and was selected unchanged into a specific Provider Step. It may precede CF acceptance of the materialize result and does not prove Provider received a request. `ChildWorkResponse.Adoption`, Context revision and related quotas depend on this selection fact; cancellation retains original selection rather than rolling it back to never selected.

CF acceptance of continuation, consumption of Effect result and retention of accepted facts remain determined by CF commits. Successful Session publication additionally requires accepted terminal facts and Child ready/barrier. Every new external call checks current permissions, deadlines, cancellation and original Session publication gate. An existing selection receipt permits rereading the original decision only, not new dispatch.
These three facts require no second execution state, Step emission or general commit callback.

A complete Child TOOL message may already be part of accepted facts before selection of a subsequent Step. History reuse and Prefix Fork first require a reusable complete published or settled prefix from source Run. Reject an active Run that lacks such a prefix.
Even eligible history must verify provenance from original `child-collect-prepare`, `tool`/`tool:result` receipts, exact input and complete TOOL message. Presence of `adoption_ref` is not the provenance entry condition. Validate existing adoption proof when present; reuse also checks original Child target's current read permission and settlement/closure. Reusing history in another Run does not backfill adoption for old work.

See [PostgresChildSelections](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelections.java), [provenance evidence tests](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelectionEvidenceTest.java), [history closure tests](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresForkHistoryTest.java) and [frame contract tests](src/test/java/io/github/ohyusu/longo/durable/protocol/DurableAgentFrameTest.java) for source and regression boundaries.

## Native Effect observation

`PostgresSessionEffects` reads original Run, selected Tool Effects and attempts via the first-party PostgreSQL Store's narrow `observeEffects` interface. It reuses the original transaction connection and obtains a complete bounded collection in one SQL statement snapshot. Multiple READ COMMITTED queries on the same connection are not treated as one snapshot.

Observation contains at most 4096 Effects, 65536 attempts and 64 MiB of input; Longo also limits attempts per Effect. Exceeding bounds, missing Run or active purge rejects partial evidence. An empty collection is returned only when the original Run exists and this filter is genuinely empty. Evidence retains the current attempt token used in dispatch classification; ordinary result receipt does not become proof of application or consumption. Consistency covers only this native observation, not a global snapshot of prior Longo receipt reads and subsequent Session projection.

See [PostgresSessionEffects](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffects.java) and [native observation tests](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffectsNativeObservationTest.java) for consumption and classification.

## Projection, failure, stop and recovery

`DurableAgentEmissionSource` reads verified before/after Agent frames, requires an unchanged message prefix and generates self-contained new messages, usage and phase/outcome facts. Payload is stored with the fact; frame ref is provenance only. Projection reconstruction does not depend on expanding additional payload. Facts exceeding the 4 MiB per-Turn limit must be explicitly handled, never silently truncated.

`pendingProjection(limit)` discovers Runs with new accepted prefixes or sealed state in the current scope.
Applications can perform this read-only discovery on startup, after notification or periodically and call `project(runId, batchSize)`. The loop copies facts only, not Process execution or Provider/Tool invocation. Multiple projectors converge through original Session/admission locks.
Each read returns at most 256 items and approximately 4 MiB of payload; JDBC streaming bounds residency. Missing items, incorrect digests and invalid seals fail closed without advancing cursor or releasing gate. The next item not returned in a page remains for subsequent reading.

Projection uses Session head → admission lock order without write-locking CF Run. Fact append and cursor advancement share a transaction. At native `finalSequence`, final append, settlement and release commit together.
An old projector retry returns original settlement without appending old content to a Session already running a new Run.
`FAILED`/`CANCELLED` also converge after projecting the final accepted prefix; terminal state is retained in settlement. Do not fabricate Agent Stopped, assistant response or proof that an Effect was not executed.

`NO_SESSION` creates no temporary Session or gate, but still verifies accepted prefix and records cursor and terminal settlement. It does not claim subscriber consumption or construct a final chat message.

## Explicit queued input

The `cfa_durable_submission` table represents an accepted input obligation not yet bound to Run. PENDING creates no Run, appends nothing to the active Session canonical head and consumes no Provider/Tool fees. It is not the CF execution queue.
Receipt APPLIED means atomically bound to a Run, not execution success.

Default history is the latest settled history at apply time; a fixed `historyHead` can also be supplied. Definition digest, original payload, history policy, expiresAt and absolute business deadline freeze on first admission. The first-party initial version uses an end-to-end deadline: `deadline` must fall within the first admission's `maxDuration`, including queue waiting; retries do not renew it. Queue expiry and execution deadline are persistent facts, not in-memory timers deciding whether expired inputs can execute.

Promoter prepares a fixed snapshot outside the transaction, then rechecks Session idle state, FIFO head, history head, deadline and original intent inside the transaction and writes admission, INPUT, CF Run and APPLIED association together. Concurrent promoter, withdraw and expiry have one winner.
Immediate submit does not bypass queued input. Permanently invalid encoding and fixed `historyHead` provably bisecting a settled Run according to immutable settlement facts return explicit REJECTED. Even zero history-message budget requires position-boundary validation. Unknown schema, fact corruption and database failure are not permanent invalid input. Temporarily missing historical deployment remains pending until recovery or original deadline.
Cross-Session and projection scans rotate using discardable in-memory cursors. Each round freezes input sequence upper bound and PostgreSQL admission-time upper bound. Continuous new inputs or Runs cannot indefinitely extend the current round; old items after temporary failure recovery can be revisited. A bad prefix cannot permanently starve later healthy Sessions. Cursors grant no execution authority; restart scanning after loss.

## Background tasks and result notifications

`client.startBackground(parentRunId, stableLogicalCallId, statelessChildCommand, targetSessionId)` commits an independent CF Run, original admission and handoff association in one transaction, then returns `jobRef` (the child RunId).
Retrying the same logical call returns original jobRef first; different intent rejects. Parent Run completion or cancellation does not cascade cancellation of admitted child Runs; this is an explicit DETACHED contract. Stop children via normal scoped Run control.

This entry is explicitly authorized by Host and is not automatically registered as a model-callable Tool. Each parent Run admits at most 16 background children, which cannot delegate recursively. Each child has an explicit independent budget; this is not a total account reservation or inheritance of parent workspace write permission. Workspace, credential, account budget and other resource owners enforce their own authorization and mutual exclusion.

Initial version chooses NOTIFY_ONLY. After background completion, save a result-reference notification for the target Session; query original CF/Longo result for content. Notification carries native terminal variant and separate Agent termination. `Completed` variant does not masquerade as business success.
Notification does not backfill old tool-call, become a USER instruction directly or trigger another model call automatically. If users need an explanation, they initiate a new Turn through normal input and applications read corresponding results with trusted capabilities. A foreground Tool invoking this entry should close the current group using jobRef as complete Tool result; task execution and delivery do not depend on continued life of the foreground observer.

`notifications(sessionId, afterSequence, limit)` cursor is allocated when result is actually delivered. Delivery to the same target commits serially, preventing missed tasks created earlier but completed later. A busy target Session can receive independent notifications without canonical-head mutation.
Result-read failures expose health faults and rotate for retry without blocking later healthy delivery. `acknowledgeNotification(jobRef)` is explicit read acknowledgment and cannot occur before delivery; task termination, notification delivery and user acknowledgment are separate facts.

## Retention and failure domains

This version retains original admission, native Run/publication and Session facts completely, including NO_SESSION.
Admission requires native publication acknowledgment; projection settlement does not send this retention acknowledgment. Unacknowledged state is a prerequisite barrier to whole-Run cleanup. No unified release protocol exists yet; external cleanup processes must not send acknowledgment on its behalf.
Agent admission foreign key constrains only physical deletion of source Run: native cleanup may first mark purging and delete facts in batches. The foreign key is not a mechanism preventing logical purge or guaranteeing complete recovery.

Retention of the whole Run and consumed execution records are distinct:

| Fact | Current retention and recovery rule |
| --- | --- |
| Original admission, Run/publication, Session facts | Retain original identity and publication facts; settlement does not release native whole-Run retention barrier |
| Consumed native Effect / Wait | May be independently cleaned by explicitly configured or manually invoked native retention; not protected by publication acknowledgment, admission foreign key or execution pause |
| Longo business receipt, Prepared and payload | No automatic cleanup in this module; ordinary Tool retains original receipt before returning to CF, and subsequent business-fact reads prefer retained receipt |

CF automatic retention is disabled by default. When enabled explicitly, occurrence cleanup processes only consumed records without pending Outbox delivery.
When a Wait result is consumed, the same native Turn transaction saves updated continuation and any generated successor Effect inputs.
Even if Run remains retained, a purged Wait cannot provide same-value callback replay and native Effect-row query no longer returns cleaned records.
Configure callback retry window and diagnostic retention accordingly. Missing original Longo receipt or referenced payload needed for confirmed-result replay is an integrity issue, not proof of nonexecution or justification for redispatch.

General CF acknowledgment is an outer-policy reconstructable GC hint, not original Session fact or permanent idempotency ledger.
Deployment owns capacity planning, backup, recovery and historical artifact retention; projection success alone cannot justify cleaning source facts.

Trusted Hosts sharing CF Store must still share compatible evidence/Inbox domains and exact deployment resolver.
Each Worker must resolve historical deployments and evidence for every claimable Run in the Store. Scope-bound facade provides access authorization, not shared-queue capability routing. Separate trust domains use independent kernel storage domains.
Scope-owned API isolates request/Session/Run access; it grants no underlying database credentials to untrusted tenants and promises neither isolation from database administrators nor automatic database-upgrade compatibility.

## Regression

`AtomicAdmissionProjectionConformanceTest` uses real PostgreSQL and current paired CF artifacts, covering mid-admission rollback, lost commit ACK, same-key race, same-key conflicting intent, gating, original receipt replay, batch projection rollback, missing/corrupt items, NO_SESSION, SessionMutation, cross-scope, retention and new-Host execution/projection of compiled/interpreted Agents.
CF's `DurableEmissionStoreContract` verifies lease fencing, final cursor, stop precedence, retention and page payload budgets across PostgreSQL/MySQL.
`ScopedHostConformanceTest` uses complete first-party assembly and a separate empty `LONGO_SCOPED_TEST_URL` database, checking current authorization and Run-bound Wait ownership while workers are stopped; tests clean that dedicated database.
It is not multitenant worker-routing verification. Host assembly and deployment guarantee resolvability of historical artifacts and evidence.

```sh
export LONGO_PROTOCOL_TEST_URL=jdbc:postgresql://127.0.0.1:53336/isolated_protocol_database
./mvnw -Pcompileflow-integration,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=AtomicAdmissionProjectionConformanceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

This URL must point to a dedicated database for this test. Cases inject deletion and digest corruption into publications they created. Do not reuse production or other workers' databases.

Additional real-PG verification is provided by `SubmissionQueueConformanceTest`, `PostgresDurableAgentHistoryConformanceTest`, `PostgresDurableApplicationConformanceTest` and `BackgroundDeliveryConformanceTest`, covering queue races, fixed history, actual next-turn calls, application reconstruction, notification order, budgets, execution domains and lifecycle.
First-party application suite uses a separate `LONGO_DURABLE_APPLICATION_TEST_URL`, not the same database as the low-level multi-scope protocol fault-injection suite. Complete paired scripts must enable all these real database tests.
