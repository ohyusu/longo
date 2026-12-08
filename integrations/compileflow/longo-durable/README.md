# Durable Agent

English | [简体中文](README.zh.md)

Longo runs persistent Agent workflows through CompileFlow's `DurableProcessEngine`. Use this integration when work must survive a process restart, wait for approval or recover an uncertain external operation. Embedded Local Agents do not require PostgreSQL or CompileFlow.

For an application with sessions, request receipts and recovery, start with the [Managed application example](../../../examples/managed-application-standalone/README.md) and the [same-PostgreSQL profile](SAME_POSTGRESQL_PROFILE.md). For an embedded process integration without a session service, use the lower-level host described below.

## Authority boundaries

| Component | Responsibility |
|---|---|
| CompileFlow Durable | Track the Run, execution position, Effect, Wait, leases, retry, reconciliation and operator decisions |
| Longo | Select exact deployment bindings, validate model/tool observations, reduce them into Agent state and produce results |
| Evidence Store | Retain immutable content and receipts by digest |
| Inbox | Retain encrypted Outbox events and Wait credentials, deliver decisions and update the display |

The Process carries small continuation values instead of complete model transcripts. An external observation is saved with its original observation time; the next continuation is calculated and saved separately. A missing receipt is not proof that the external operation did not happen.

An unknown business operation remains unknown even after a timeout. Reconciliation has its own 30-second I/O deadline, not a renewed deadline for the original operation. A Durable lease does not make an arbitrary shell command safe to repeat.

## Transient model progress

Attach `DurableModelProgressDelivery` through a model binding's `withProgress` method to display live generation progress. The preview retains the original Run/Turn/Effect identities but does not enter persistent execution or recovery. A slow or disconnected observer does not change the model result. See [model progress previews](TRANSIENT_MODEL_PROGRESS.md).

## Asynchronous business operations

A regular `DurableToolExecutor` returns a terminal result. Its reconciler handles recovery after an Effect failure, not ordinary pending business work.

For a business operation requiring a long wait, compose CompileFlow's Effect → Wait → Effect. The [standalone asynchronous example](../../../examples/durable-async-operation-standalone/README.md) uses typed requests and receipts, real PostgreSQL and cross-JVM recovery with a controlled business ledger. It does not automatically suspend arbitrary Agent tools or verify third-party SaaS behavior. See [asynchronous business operations](ASYNC_BUSINESS_OPERATIONS.md).

## Fixed flows and optional controller

Longo ships two process definitions. Preparation, registration, publication and recovery use the same original definition digest.

| Flow | Enabled capabilities | Start input |
|---|---|---|
| Plain (`durable-agent`) | Neither Context nor Child | Foreground continuation |
| Managed (`durable-agent-managed-v1`) | Context, Child or both | Foreground continuation, fixed controller deadline and one continuation per enabled branch |

The values 1, 2 and 3 of `managedBranches.enabledMask` select Context, Child and both. Use Plain when neither is enabled. Disabled branches have no origin or evidence root and do not require their corresponding controllers. Context-only execution does not prepare Child collection or store empty Child receipts. An enabled Child branch follows the collection protocol.

Context waits retain the original load Effect identity and deadline. Managed preparation saves the initial foreground and enabled-branch roots for the same Session. Their origin is derived from the Run, foreground frame and controller deadline. Recovery checks the complete LOAD frame, original request duration and optional absolute deadline. Ordinary requests continue to use Plain preparation; applications do not implement a separate controller framework.

## Assembly

For sessions, durable request idempotency, history and notifications, prefer `PostgresDurableAgentApplication` ([assembly guide](SAME_POSTGRESQL_PROFILE.md)). It creates the native CompileFlow Run in the admission transaction. CompileFlow itself discovers and advances committed work.

The lower-level `DurableAgentHost` below is useful for applications without sessions or with their own business admission mechanism. First [build the paired CompileFlow dependencies](../README.md) using JDK 21. Provide PostgreSQL JDBC, a connection pool, `compileflow-durable-postgresql`, an exact historical `DurableAgentDeploymentSource` and persistent AES keys. Manage the keys in protected configuration or KMS; do not generate new ones on each startup.

Install the classpath migrations before constructing the host, with separate migration histories:

- `db/compileflow-durable/postgres/migration` — CompileFlow kernel.
- `db/longo/durable` — Longo content, receipts and encrypted Inbox.

The following variables are supplied by the application; the sample contains no default credentials.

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

The lower-level host chooses publication explicitly. `DurableAgentPublication.NONE` does not publish a Session prefix. The PostgreSQL application uses ACCEPTED_PREFIX when projecting accepted execution facts.

Retain the original `runId` before calling start. If the response is lost, read `host.agents().getRun(runId)`. The ID identifies an execution; it is not a reusable business idempotency key.

If your application separately commits an admission before creating the Process Run, persist a prepared start to cover the gap:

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

The application resolves `applicationArtifactSha256` from the exact deployment, including the runtime, adapters and application implementations, not a mutable version label. Preparation fixes the budget origin, deadline, historical binding, initial evidence reference and workflow digest. It creates no Process and calls no model or tool, although its retained initial evidence must be protected from garbage collection.

Recovery checks the exact original artifacts and initial state. Unavailable historical capability or evidence prevents creation; the application cannot substitute a new binding or extend the deadline. This preparation contract does not route existing Runs to workers. Every worker must resolve the historical deployment and its `nativeArtifactDigest`.

Replaying the same `DurableAgentPreparedStart` while the original Run and its creation evidence remain retained returns the original Run's current view, without reexecution or resetting the budget. Different valid intent returns RUN_ALREADY_EXISTS. Old Runs and strict transaction-participation starts without ordinary start credentials reject duplicates. All preparation validation still applies.

An empty `getRun(runId)` does not establish that creation never happened: the Run may be under retention cleanup or already deleted. Retry the same prepared value only within a proven startup recovery window where cleanup is prohibited and the storage generation is unchanged. Outside that window, or after an uncertain database replacement or restore, keep the operation pending reconciliation. The ordinary convenience start chooses a new budget origin each time.

Before approving a tool, authenticate the actor and check access to the original tenant and Run. Keep Wait credentials on the server:

```java
var pending = inbox.pending(runId);
inbox.complete(runId, eventId,
        DurableToolApprovalDecision.approve(authenticatedActor, auditReason), host.agents());
```

`pending()` lists at most 100 projected Inbox items. It does not grant authority to act. `requestRef` refers to the exact approval content; an authorized application can read `DurableAgentFrame.toolApprovalRequest()` through `EvidenceDocuments` and show it according to its disclosure policy. Do not log frames, payloads or keys. Identical decisions can be retried; conflicting decisions are rejected. Deduplicate Outbox deliveries by event ID rather than assuming order.

Set an optional absolute business approval deadline with `DurableToolAdmissionDecision.requireApproval(..., deadline)`. If absent, the initial admission defaults to 24 hours from the current time. The effective deadline is the earlier of the business and Run deadlines, rounded down to milliseconds and stored with the original interaction and Wait. It is not recalculated during recovery.

Before reserving the interaction or Managed preparation, `DurableScheduleTime.requireWaitDeadlineAt` validates the combined effective deadline. The supported persistent range is 1000-01-01T00:00:00Z through 9999-12-31T23:59:59.499Z inclusive. An out-of-range effective deadline closes the batch with `HOST_FAILURE/tool-admission.invalid-deadline`. A business deadline of Instant.MAX can still be valid when a finite Run deadline brings it into range.

CompileFlow writes the committed `WaitOutcome` (COMPLETED or TIMED_OUT) through `outcomeVariable` after applying the completion payload. It does not decide business approval. Longo binds each interaction to its original identity: approval/question use `requestRef`, Context/Child controller rounds use the load Effect ID as `waitRequestId`, and child collection uses the prepare/tool Effect ID. Identical controller state does not make two waits interchangeable.

Longo saves the original decision, Wait outcome and first application observation time (`observedAt`) and rereads the winning receipt before using it. `observedAt` differs from the native Store's `resolvedAt`; a later application observation does not change whether a historical decision was timely. New business deadlines may be based on that observation, but dispatch still checks current authorization, cancellation and deadlines. Later effects use explicit retained input rather than implicit previous-Wait metadata.

If the Run deadline governs expiration, the result is `LIMIT_REACHED/budget.duration`; an earlier business approval expiration is `approval.expired`. Equal deadlines at millisecond resolution are Run-constrained. Inbox scanning cannot override native expiration.

### Child collect deadlines and recovery

For `child_collect`, timely delivery means that the parent has verified and stored the complete child delivery, and the DELIVERED observation's `observedAt` is strictly before `PreparedCollect.deadline`. The parent samples PostgreSQL `clock_timestamp()` under its authority lock after verifying the child result and material. Observation, delivery link and receipt commit together. The timestamp is the decision time within that transaction, not its commit completion time.

Child completion, sending a notification, ending a CompileFlow Wait or starting a later Effect does not establish timely delivery. `delivery_ref` and `delivery_effect_id` are set together once. The latter identifies the exact receipt by Run, `pg-child-observe` and work request. Verify DELIVERED and the original digest; keep the receipt for the work/Turn lifetime. Missing or mismatching evidence is an integrity failure, not expiration.

| Retained fact | Collection decision |
|---|---|
| Delivery observed before deadline; Wait completed | Collect original delivery |
| Delivery observed before deadline; notification arrives after Wait timeout | Collect original delivery; native TIMED_OUT remains unchanged |
| Delivery observed at or after deadline | Record CHILD_SOURCE_UNAVAILABLE, regardless of Wait outcome |
| No delivery; Wait timed out | Record CHILD_SOURCE_UNAVAILABLE |
| No delivery or existing disposition; Wait completed | Reject inconsistent evidence |
| Collect Effect already has a decision | Reuse it |
| Work already has settlement, closure or cancellation | Preserve that disposition |

A regressing database clock cannot make a previously late observation eligible. A child's terminal state alone is not delivery to its parent. A timed-out Wait has no payload; do not reuse an old `childCollectWake`. The first `Collected.observedAt` records collection, not the earlier delivery time. Collection returns accepted material, not proof of later adoption or permission to increase a budget, extend a deadline or perform a new side effect.

The host receives delivery and interaction-maintenance roles explicitly. The example borrows the same Inbox for both. Decorated delivery (authorization, routing or telemetry) does not automatically expose the maintenance role. The PostgreSQL Inbox scans at most 100 items per round, with a fixed database cutoff and sorting upper bound. It retains a failed item, continues past individual decryption/parse/cleanup failures, and pauses when the database is unavailable. Its cursor is a rebuildable memory hint.

Monitor `interactionDeliveryHealthy()` and `interactionDeliveryFailure()`; a complete error-free round restores health. Diagnostics omit plaintext, Wait credentials and raw exception messages. Monitor native Effect, Outbox and Run state separately. A custom `DurableOutboxSink` must provide durable reception, credential protection and display-state convergence.

`stop()` stops local work acquisition and expiration delivery; `close()` closes resources owned by the host. The application closes the borrowed DataSource, store, deployment source and Inbox and manages the keys. Connection pools must provide idle auto-commit connections with bounded acquisition, socket and network waits. SQL query timeout alone does not bound connection acquisition. Synchronous tools and reconciliation adapters must respect deadline and interruption.

## Storage and deployment constraints

All hosts sharing a Durable Store must use the same evidence and Inbox domains and keys, and resolve the original deployment. A tenant column in Longo tables does not isolate the native kernel; use separate stores for different trust domains.

| Evidence limit | Maximum |
|---|---|
| Content block | 256 KiB |
| Logical document | 128 MiB |
| Expanded JSON nodes | 1,000,000 |
| Logical nesting / reference depth | 128 levels |
| Block visits per expanded read | 200,000 |
| Expanded block bytes per read | 256 MiB |

Content is divided by structure and reuses identical blocks. Small array fragments and bounded scalar objects can be inline. Before publishing a reference, check the expanded read limits; inline values are included. The bounded read cache is restricted to the authorized read scope and cache hits count toward expansion budgets.

Store only confirmed receipts; identical receipt replay is idempotent, while identity reuse or conflicting observations fail. Replaying a result also checks the referenced Frame. Missing bytes or a digest mismatch is an integrity error, not proof of nonexecution.

Restrict database roles from altering content or receipts. No automatic Longo cleanup is provided for these materials. Do not delete blocks referenced by a Run or receipt. Configure native consumed Effect/Wait retention independently; retaining the Run does not retain every execution record. See [retention and failure domains](SAME_POSTGRESQL_PROFILE.md#retention-and-failure-domains).

Install fresh schemas and retain the exact artifacts needed by active Runs. Validate failover/PITR, external-resource fencing and long-running capacity for the actual deployment; the integration does not guarantee these merely by being configured.

## Same-PostgreSQL Session profile

The [same-PostgreSQL profile](SAME_POSTGRESQL_PROFILE.md) describes atomic admission, the Session write gate, accepted-fact publication, projection and NO_SESSION execution. Original admission receipts remain separate from terminal settlement. Frame schema 4 is the current complete format. Source selection, native execution acceptance and actual model dispatch are separately recorded, including historical Child provenance and bounded native Effect observations.

For database restore, original-writer isolation and independent target receipt verification, see the [PostgreSQL recovery drill](POSTGRES_RECOVERY_DRILL.md).

## Tool terminal contract

STOP, UNKNOWN and output rejection take precedence over `completesRun` in Local and Durable. A successful completing tool returns an admitted plain-text final message and records skipped calls without another model request. This path uses the tool's output schema rather than the Agent's model-answer schema or finalization gate. Resource content or oversized completion representations cause explicit failure while preserving the full tool result. STOP diagnostics are separate bounded nonempty text; multimodal tool results remain unchanged.

Durable UNKNOWN uses native Effect recovery. The raw receipt records the adapter observation; the result receipt records reduction. Neither alone proves the native Effect result committed.

## Verification

After building the paired artifacts (including compileflow-tbbpm, compileflow-durable-runtime and compileflow-durable-postgresql), run the development checks against a dedicated PostgreSQL instance:

```sh
./mvnw -Pcompileflow-durable -pl :longo-durable -am clean verify

export LONGO_DURABLE_TEST_URL=jdbc:postgresql://127.0.0.1:55439/compileflow_agent_test
export LONGO_DURABLE_TEST_USER=postgres
export LONGO_DURABLE_TEST_PASSWORD=your_test_database_password
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am clean verify
python3 scripts/test_verify_durable_conformance.py
```

For release verification, follow the [paired upstream workflow](../../../.github/workflows/compileflow-upstream.yml) and [strict report checker](../../../scripts/verify-durable-conformance.py). In addition to the single-database setup, use separate databases for:

- `LONGO_PROTOCOL_TEST_URL`, `LONGO_DURABLE_APPLICATION_TEST_URL`, `LONGO_SCOPED_TEST_URL`, `LONGO_ADMISSION_CRASH_TEST_URL`.
- `LONGO_MATERIAL_STORAGE_TEST_URL`, `LONGO_DURABLE_HOST_ISOLATION_TEST_URL`, `LONGO_MANAGED_MAIN_TEST_URL`.
- `LONGO_MANAGED_OBSERVATION_TEST_URL`, `LONGO_MANAGED_CONTROL_TEST_URL`, `LONGO_MANAGED_SESSION_UPDATE_TEST_URL`, `LONGO_MANAGED_TURN_PAUSE_TEST_URL`.
- `LONGO_MANAGED_RESULT_CONNECTION_TEST_URL`, `LONGO_MANAGED_TURN_PUBLICATION_TEST_URL`, `LONGO_MANAGED_CONNECTION_TEST_URL`.

The recovery drill also needs `LONGO_RECOVERY_ADMIN_URL`, management privileges and PostgreSQL tools; the standalone Session integration tests use the separate `longo.test.postgres.*` properties from the workflow. Record `build_start=$(date +%s)` before the complete build and run the report checker after producing all reports:

```sh
python3 scripts/verify-durable-conformance.py \
  --reports-not-before "$build_start" --output target/durable-conformance-evidence.json
```

Ordinary database tests skip when URLs are absent; the strict checker rejects missing, stale, failed or skipped required cases and records paired artifact digests. Default test credentials are postgres and an empty password; configure the test connection explicitly. Tests intentionally alter data and create external ledgers. Never use production or a shared business database. Actual reports determine whether the candidate passed the requested scenarios.

## Product integration and acceptance boundaries

The same-PostgreSQL application already supplies atomic admission, request receipts and Session projection. Integrate it with the application's identity, permissions, approval UI and operations. The low-level flow supports question Waits and receipts; the formal Session Interaction API currently exposes tool approval only. Do not expose question input through it merely because the flow has a Question route.

Verify workspace fencing, database failover, capacity and retention in the real environment. See [architecture](../../../docs/architecture/LONGO_ARCHITECTURE.md) for execution semantics.

## Optional same-database product contract and business recovery

Use [same-PostgreSQL admission and projection](SAME_POSTGRESQL_PROFILE.md) for a shared database transaction. The authenticated host constructs `ScopedDurableAgentService` to protect queries, control commands, decisions and projection using existing services. Do not expose unscoped APIs directly to browsers.

Use [business recovery](BUSINESS_RECOVERY.md) to select target-side idempotency and proof contracts. Local Desktop uses its separate file-backed Session persistence; it does not participate in an atomic PostgreSQL transaction.
