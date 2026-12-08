# Same-PostgreSQL atomic admission and Session projection

English | [简体中文](SAME_POSTGRESQL_PROFILE.zh.md)

Choose this deployment profile when an application needs a persistent Session and an atomic record of the accepted request and its Run. The Session service and CompileFlow Store use the same PostgreSQL transaction. Only one component may write the canonical records of a given Session.

## Minimal kernel boundary

CompileFlow executes the Run, tracks accepted Turns, Effects and Waits, and handles stop and sealing. Its publication interface stores opaque bounded `(schema, payload, digest)` facts, an increasing sequence and terminal `finalSequence`. Only a Turn that obtains the current Run lease can commit candidate facts and its continuation together. An external observation or Longo receipt alone is not an accepted execution fact.

Longo maintains the Session head, original admission and immutable Session facts. An unreleased admission is the Session's write gate. A queued submission records an input not yet admitted as a Run; background records associate Runs and result notifications. Neither is a second execution state machine. `SessionMutation` uses its own idempotency namespace to append explicit edits or reconciliation facts when the gate is idle; it cannot overwrite old messages.

## Deployment and assembly

Build the [paired CompileFlow dependencies](../README.md) and install migrations from `db/compileflow-durable/postgres/migration` and `db/longo/durable`, with separate Flyway histories. Longo's initial `V1__evidence.sql` creates the tables for accounting, atomic admission and projection, queued inputs, background tasks and the execution domain. Install schemas before starting the application.

Use `PostgresDurableAgentApplication` to assemble the CF Store, evidence, encrypted Inbox, admission, history, projection, queue promotion and result delivery over one borrowed DataSource. The application manages its own scanners and native Host, so callers do not implement a recovery worker.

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

Keep the original request ID, message IDs and content, budget, definition digest, target and history policy for retries. Calling `AgentRequest.text()` again generates a different message ID. An already busy Session rejects `submit`; a committed Run waiting for worker capacity is already an execution obligation and needs no extra queue. Use `client.enqueue(command, expiresAt)` to record a queued submission without creating a Run. The promoter selects history under the frozen history policy after the Session is idle and the submission reaches the head of the queue.

The types under `durable.admission` describe commands, receipts, queued inputs, background jobs and notifications. The definition digest must identify the exact `DurableAgentBindingIdentity`, not a mutable alias. Each worker must resolve the retained historical deployments.

The standard assembly requires a dedicated database, the public schema, one fixed authenticated scope and a persistent 32-byte AES key. Construction validates the scope and key fingerprint and rejects foreign domains, keys or native Runs without Longo admission. Compatible hosts in that domain may share the Store. Lend idle auto-commit connections, not connections participating in someone else's transaction, and configure pool acquisition, connect and socket deadlines. Construction leaves workers stopped; `start()` acquires work, `stop()` is restartable, and `close()` ends owned resources and new high-level admission. Database records remain.

The application binds the native Host's actual engine to the PostgreSQL admission facade. `app.scoped(currentAccess)` supplies current permission checks. Delivery and interaction maintenance are separate borrowed roles; a delivery decorator does not automatically expose maintenance. An accounted model's generation entry and accepted-evidence reader share the frozen model ID and policy; both must preserve current routing and authorization. Close application-owned scanners and Host through the application, not the borrowed engine separately. The DataSource, Store, historical source, external models and tools remain application-owned.

For an executable deployment, see the [Managed reference application](../../../examples/longo-example-managed/README.md) and [Managed installation guide](../../../packaging/managed/README.md).

The following lower-level API is for trusted integrations needing their own same-database assembly:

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

The protocol borrows the actual admission Store and transaction connections. Apply connection wrappers, fault injection and resource settings to the DataSource that constructed that Store; do not pass a second one. The trusted Host checks current authorization before calling the low-level protocol. Use the complete scoped application facade for ordinary authorized clients.

The authenticated Host fixes `trustedScope`; it cannot come from model output or a request-supplied tenant. `canonicalOriginalIntent` includes request semantics, Session and fixed expected head; the protocol separately checks the Session target. Request IDs are unique within a scope. Reusing one for a different intent fails.

Prepare the exact deployment, immutable evidence and Process registration outside the transaction; this does not call a model or tool. It may leave unreferenced immutable material. Within the transaction, lock Session head before admission and atomically save the original receipt, optional INPUT/head and native Run.

`PostgresDurableAdmission` binds the actual engine and Store, rather than exposing the internal new-Run record. `stage(connection, prepared, true)` participates in the caller's explicit transaction on the same physical database. It does not commit, roll back, close, change auto-commit or execute business code. The engine's operation gate covers prepare/stage, not the caller's eventual commit, so the transaction owner must drain it on shutdown. CF's opaque Prepared is an engine-bound transaction value. Longo's `DurableAgentPreparedStart` retains inputs for validation. Neither is a receipt proving admission.

An accepted same-key retry returns the original receipt before resolving current aliases, checking a new head or preparing again. If another admission wins after the initial empty lookup, a high-level request resolves the winner using the original command even if its own head check or preparation fails. If the supplemental lookup fails, preserve both failures. An original receipt never bypasses current authorization or target validation.

After a lost commit acknowledgment or unique-key race, query the receipt with a new connection after the original transaction ends; do not rerun preparation or the transaction callback. `DurableAgentProtocolException.Failure.OUTCOME_UNKNOWN` means the commit cannot be established, not that it rolled back. A conflicting intent returns INTENT_CONFLICT. Managed Session retains its own UNKNOWN admission classification. `lookup` and `submit` return the immutable original admission; `inspect` and `project` return current projection state.

The same-database profile projects its own Session facts; do not bind the older Session projection Effects. `PostgresDurableAgentHistory` reads bounded backward pages at a fixed input horizon, checking settlement, contiguous sequence, input offsets, digests and message causality. Persisted open tool-call groups remain intact; the next request uses only a reusable closed prefix. Missing/corrupt facts or unsupported mutation schemas fail. The suffix obeys both the application limit and the request's `maxInputMessages`, including instructions and new input.

`DurableAgentInvocationHistory` stores the Session, fixed position and history with the initial Frame. The runtime does not reread the current head. Frame schema 4 has 23 required properties: optional `invocationHistory` and `acceptedAt` are explicitly null when absent, and `interactions` is always present. Session invocations retain both history and admission time; direct invocations may omit both explicitly. Nested positions, counts and preparation references must also be complete. Earlier schema-4 bytes that omitted nulls are not upgraded automatically. Keep the exact historical artifacts and verify preparation content and identity; format validation alone is insufficient. CompileFlow treats the continuation as opaque. Do not combine append and gate writers for one Session.

## Input selection, accepted execution and provenance

The original `materialize:result` receipt and Context/Child adoption record a source selection for a particular model step. This can happen before CompileFlow accepts the materialize result. It does not prove that the model request was sent. Child adoption, Context revisions and their quotas refer to that selection; cancellation does not erase a committed selection.

Native commits establish acceptance and consumption of an Effect. Session publication additionally requires accepted terminal facts and the Child ready/barrier condition. Every new external call checks current authorization, deadline, cancellation and Session publication gate. A selection receipt allows rereading the original decision, not another dispatch.

A Child tool message may be accepted before a later step selects it. Before history reuse or Prefix Fork, verify that the source has a reusable published or settled prefix. Reject active Runs without one. Verify original `child-collect-prepare`, `tool` and `tool:result` receipts, the exact input and complete TOOL message. An `adoption_ref` is not required to begin provenance verification; if present, validate it. Reuse also checks the original child's current read permission and settlement/closure. Reusing history does not retroactively adopt the old work.

See [PostgresChildSelections](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelections.java), [provenance tests](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresChildSelectionEvidenceTest.java), [history tests](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresForkHistoryTest.java) and [frame tests](src/test/java/io/github/ohyusu/longo/durable/protocol/DurableAgentFrameTest.java).

## Native Effect observation

`PostgresSessionEffects` uses the PostgreSQL Store's narrow `observeEffects` interface to read the original Run and selected tool Effects/attempts. One SQL statement on the transaction connection provides a single snapshot. Multiple READ COMMITTED statements do not provide that guarantee merely by sharing a connection.

The native observation is bounded to 4,096 Effects, 65,536 attempts and 64 MiB of input; Longo additionally limits attempts per Effect. Missing Run, purge or exceeded bounds reject incomplete observations. Return an empty collection only when the Run exists and the filter has no matches. Retain the current attempt token for dispatch classification; a result receipt is not proof of adoption or consumption. This consistency guarantee applies to that native read, not a global snapshot of Longo receipts and later projections.

See [PostgresSessionEffects](src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffects.java) and [native observation tests](src/test/java/io/github/ohyusu/longo/durable/postgres/PostgresSessionEffectsNativeObservationTest.java).

## Projection, failure, stop and recovery

`DurableAgentEmissionSource` compares verified before/after Frames. It requires an unchanged message prefix and produces self-contained new message, usage and phase/outcome facts. Each payload is stored with its fact; its Frame reference is provenance. The projection need not reconstruct the payload by loading that Frame again. Reject oversized facts rather than silently truncating the 4 MiB per-Turn limit.

Use `pendingProjection(limit)` to discover Runs with new accepted facts or a sealed terminal state, then `project(runId, batchSize)` to copy the facts. This does not execute the Process, model or tools. Projectors converge through the original Session/admission locks. Pages contain at most 256 items and approximately 4 MiB of payload; JDBC streaming limits residency. A missing item, invalid digest or seal prevents cursor advancement and gate release. Items omitted due to page size remain available for later reads.

Projection locks Session head before admission, without write-locking the CF Run. Fact append and cursor advancement commit together. At native `finalSequence`, final append, settlement and gate release share one transaction. Retrying an old projection returns the original settlement, never appending old facts to a Session executing a newer Run. FAILED and CANCELLED also project their accepted prefix and preserve the actual terminal state; do not invent an assistant response or proof of nonexecution.

NO_SESSION creates neither a temporary Session nor a write gate. It still verifies the accepted prefix and records the cursor and terminal settlement. This does not establish subscriber consumption or create a final chat message.

## Explicit queued input

`cfa_durable_submission` records an accepted input before a Run exists. PENDING does not create a Run, append to the active canonical history or incur model/tool cost. APPLIED means the input was atomically assigned to a Run, not that the Run succeeded.

Default history selection uses the latest settled prefix at application time, or a caller can specify a fixed `historyHead`. Freeze the definition, payload, history policy, expiry and absolute business deadline at initial admission. The deadline must lie within the original `maxDuration`, including queue wait. Retries never renew it.

The promoter prepares the snapshot outside the transaction, then rechecks idle Session, FIFO head, history head, deadline and intent inside it. Admission, INPUT, Run and APPLIED association commit together. Promotion, withdrawal and expiry have one winner. Immediate submission cannot bypass older queued input.

Reject permanently invalid encoding or a fixed history position proved to bisect a settled Run, even when the request's history budget is zero. Unsupported schemas, corrupt facts or database failure are not known invalid input. A missing historical deployment can remain pending until restored or the original deadline expires.

Scanners rotate across Sessions and Runs with discardable memory cursors, bounding each round by the input sequence and PostgreSQL admission-time cutoff. Continuous arrivals or a bad prefix cannot permanently starve later healthy work. A lost cursor can be rebuilt; it grants no execution permission.

## Background tasks and result notifications

`client.startBackground(parentRunId, stableLogicalCallId, statelessChildCommand, targetSessionId)` atomically commits a separate native Run, its original admission and handoff association. It returns a background job with `jobRef` (the child RunId). Retrying the same logical call returns the original job; another intent fails. DETACHED means that parent completion or cancellation does not cancel admitted children. Use scoped Run control to stop them.

The host explicitly authorizes this API; it is not automatically a tool. A parent may admit at most 16 background children and they cannot delegate recursively. Each has its own budget. Workspace permissions, credential use, total account budget and resource mutual exclusion still need application checks.

NOTIFY_ONLY saves a result reference for the target Session after background completion. Read the original native/Longo result for content. Native terminal variant and Agent termination are distinct; Completed does not imply business success. A notification does not rewrite an old tool call, add USER instructions or start another model request. To explain the result, submit a new normal Turn with authorized access to the material. A foreground tool invoking this API can use the accepted job reference as its complete result.

Delivery assigns the sequence; `notifications(sessionId, afterSequence, limit)` reads notifications using that sequence. Deliveries to one Session commit serially, so a task that finishes late is not missed. Notifications need not change the canonical history of a busy Session. Read failures report health problems and rotate for retry without blocking later healthy work. `acknowledgeNotification(jobRef)` acknowledges a delivered notification, not task termination or user adoption; it cannot precede delivery.

## Retention and failure domains

Retain original admission, native Run/publication and Session facts, including NO_SESSION. Admission requires native publication acknowledgment before whole-Run cleanup; Session settlement does not issue that acknowledgment. No unified release protocol is provided, so external cleanup must not send it on Longo's behalf. The admission foreign key prevents only physical source-Run deletion, not the preceding logical purge or partial deletion of facts.

| Record | Retention rule |
|---|---|
| Original admission, Run/publication, Session facts | Settlement does not release the whole-Run retention barrier |
| Consumed native Effect or Wait | Independent explicit native retention; not protected by publication acknowledgment, admission foreign key or pause |
| Business receipt, Prepared and payload | No automatic Longo cleanup; retain original receipt before returning to CF and prefer it for business-result reads |

CompileFlow automatic retention is off by default. When enabled, it can clean consumed occurrences without pending Outbox delivery. Consuming a Wait saves the updated continuation and successor inputs in the same native Turn transaction. A retained Run does not preserve replay of a purged Wait or query of purged Effects. Configure callback retry and diagnostic windows accordingly. Missing required Longo receipt or referenced payload is an integrity error, not proof of nonexecution.

Native acknowledgment is a reconstructable cleanup hint, not a Session fact or permanent idempotency ledger. Deployment owns capacity, backup, recovery and historical artifact retention. Projection success alone cannot justify deleting its source.

Hosts sharing a Store must agree on evidence/Inbox domains and resolve all claimable historical deployments. Scoped authorization does not route work to compatible workers; separate trust domains require separate kernel stores. The API isolates scoped request/Session/Run access, not database administrators, and grants no database credentials or automatic upgrade compatibility.

## Regression

`AtomicAdmissionProjectionConformanceTest` tests real PostgreSQL admission rollback, lost commit acknowledgment, same-key races/conflicts, Session gating, receipt replay, projection rollback and corruption, NO_SESSION, SessionMutation, scope isolation, retention and reconstructed hosts in compiled/interpreted modes. `DurableEmissionStoreContract` in CompileFlow checks lease fencing, final cursor, stop precedence, retention and page limits on PostgreSQL/MySQL.

`ScopedHostConformanceTest` uses a separate empty `LONGO_SCOPED_TEST_URL` database for current permissions and Run-bound Wait ownership with workers stopped. It is not shared-queue tenant routing.

```sh
export LONGO_PROTOCOL_TEST_URL=jdbc:postgresql://127.0.0.1:53336/isolated_protocol_database
./mvnw -Pcompileflow-integration,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=AtomicAdmissionProjectionConformanceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

Use a dedicated protocol test database; the tests deliberately delete and corrupt their own publication records. Never share this database with production or other workers.

`SubmissionQueueConformanceTest`, `PostgresDurableAgentHistoryConformanceTest`, `PostgresDurableApplicationConformanceTest` and `BackgroundDeliveryConformanceTest` cover queue races, fixed history, actual next-turn model calls, application reconstruction, notifications, budgets and lifecycle. The application suite uses a separate `LONGO_DURABLE_APPLICATION_TEST_URL` database. Follow the paired workflow to run all required database cases.
