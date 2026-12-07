# Durable Agent

English | [简体中文](README.zh.md)

Longo executes durable Agent workflows through CompileFlow's `DurableProcessEngine`.

## Authority boundaries

- Durable: Run, program counter, Effect, Wait, leases, retries, reconciliation and Operator.
- Agent: exact deployment binding, Step/Provider/Tool observations, pure causal reduction and business results.
- Evidence Store: content-addressed immutable payloads and receipts; it does not manage Run state.
- Inbox: encrypts retained Outbox events and Wait credentials, delivers authenticated decisions and converges display state; deadlines are adjudicated by the kernel's Wait transaction.
- Local: independent of PostgreSQL and Durable; not forced into a persistent workflow.

Process and Effect inputs/outputs carry only small continuations. Each external observation first commits the original receipt and observation time, then commits a receipt for the deterministically reduced continuation. A missing receipt does not mean nonexecution.
A business timeout does not turn UNKNOWN into success; reconciliation has an independent 30-second I/O deadline.
An ordinary shell command does not become safe to retry automatically merely by holding a Durable lease.

## Transient model progress

A model binding can connect to an application-owned bounded asynchronous consumer through `withProgress(DurableModelProgressDelivery)`.
Progress is display-only for this execution, retains original Run/Turn/Effect and does not enter committed facts, recovery or result adoption.
Slow consumers, disconnects and observation errors do not alter model results. See the [transient progress contract](TRANSIENT_MODEL_PROGRESS.md) for assembly, shutdown order and independent consumer example.

## Asynchronous business operations

Ordinary `DurableToolExecutor` returns one terminal result; its reconciler is only for recovery of that Effect after failure.
Business operations requiring prolonged waiting can compose public CF `Effect → Wait → Effect`, with native Wait and Outbox managing waiting and delivery.
The [standalone consumer example](../../../examples/durable-async-operation-standalone/README.md) provides typed requests/receipts, real PostgreSQL, cross-JVM recovery and adversarial deadline acceptance. It uses a locally controlled business ledger, not a qualified fault matrix for real third-party SaaS, and does not automatically suspend arbitrary existing Tools.
See [asynchronous business composition](ASYNC_BUSINESS_OPERATIONS.md) for source verification, authority boundaries and the evolution surface of a future general Tool protocol.

## Fixed flows and optional controller

Only two fixed graphs are maintained. Publication material, registration requirements, admission and recovery use the same exact source digest.

| Flow | Enabled capabilities | Native start input |
| --- | --- | --- |
| Plain (`durable-agent`) | No Context or Child | Foreground continuation only; no controller deadline or controller authority required |
| Managed (`durable-agent-managed-v1`) | Context, Child or both | One foreground, one frozen controller deadline and an original continuation for each enabled branch |

Values 1, 2 and 3 of `managedBranches.enabledMask` mean Context only, Child only and both respectively; when all are disabled, use Plain.
Disabled branches have no origin or evidence root and do not resolve their authorities. Ordinary Tools with Context only execute directly, without Child collect preparation or empty Child collect receipts. When Child is enabled, retain the original collect protocol.
Context Wait uses original load Effect identity and frozen deadline; recovery neither regenerates requests nor extends deadlines.

Low-level Managed preparation retains initial roots of the same Session's foreground and enabled branches. Origin derives from the Run, foreground frame and controller deadline. Before recovery validate complete LOAD Frame, original request duration and optional absolute deadline.
Ordinary calls still use existing Plain preparation. There is no new controller framework or SPI that applications must implement.

## Assembly

Products requiring request idempotency, durable Session, next-turn history and background notification should prefer the first-party `PostgresDurableAgentApplication`; see [same-PostgreSQL profile](SAME_POSTGRESQL_PROFILE.md).
Ordinary requests create a CF Run in the same transaction. CF itself persists, discovers and recovers execution work; Host does not create an equivalent work queue.
The lower-level `DurableAgentHost` wiring below is retained for integrations without Session or with existing independent business assembly.

The application supplies PostgreSQL JDBC, connection pool, upstream `compileflow-durable-postgresql`, an exact `DurableAgentDeploymentSource` and persistent AES keys. Keys must be managed by protected configuration/KMS, never randomly regenerated at every Host startup. Deployment installs schemas; business requests and Host construction do not implicitly create tables.

Install these classpath migrations:

- `db/compileflow-durable/postgres/migration`: upstream kernel, using its own migration history.
- `db/longo/durable`: Agent content, receipts and encrypted Inbox, using independent history.

The following variables are injected by application assembly and contain no default credentials:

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

The low-level Host must explicitly choose publication policy; `DurableAgentPublication.NONE` here publishes no Session prefix.
The first-party PostgreSQL application that adopts committed prefixes explicitly assembles `ACCEPTED_PREFIX`.

The caller first durably retains `runId`. After lost Start response, query `host.agents().getRun(runId)` rather than blindly repeating Start. Run ID is a recovery handle, not a reusable idempotency key.

When covering the window where product admission committed but Process has not been created, use frozen start input:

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

`applicationArtifactSha256` is the immutable application deployment digest resolved by the Host. It must cover Agent runtime, adapters and their application implementations, not a mutable version alias. PreparedStart freezes budget origin, deadline, historical binding, initial evidence reference and workflow source digest. Before recovery, validate artifacts and complete initial state and start using exact source. Unavailable historical capability, artifact or payload rejects creation; never substitute current configuration or extend deadline.
Preparation creates no Process, calls no model and executes no Tool, but retains initial evidence; an unstarted admission is also a GC retention root.
This check protects frozen startup before Run creation, not worker version routing. Recovery of existing Runs still requires a compatible historical deployment resolver, binding's `nativeArtifactDigest` and Host deployment policy.

While the original Run and first-creation evidence remain retained, replay of the same `DurableAgentPreparedStart` returns the original Run's current view, even after advancement or completion, without resetting budget or reexecuting. Different valid start intent returns `RUN_ALREADY_EXISTS`. Old Runs and Runs created through strict transaction participation without ordinary start credentials still strictly reject duplicates. Current application artifacts, historical capabilities and initial evidence remain validated; existing Runs do not bypass these Longo constraints.

An empty `get(runId)` does not prove startup never occurred. Retention may be cleaning or may already have deleted the original Run.
Only when the product can prove it is within a startup recovery window with cleanup prohibited and unchanged storage generation may it retry the same prepared input.
After that window, or after database replacement/restore with uncertain provenance, keep the operation pending reconciliation, without automatic redispatch or RunId reuse.
This does not change the convenience Start above, which selects a new budget origin each time. The facade implements neither an implicit retry loop nor a permanent idempotency ledger.

Before completing approval, the application must authenticate actor and authorize access to the tenant/Run; browsers must not hold Wait tokens:

```java
var pending = inbox.pending(runId);
inbox.complete(runId, eventId,
        DurableToolApprovalDecision.approve(authenticatedActor, auditReason), host.agents());
```

`pending()` is an Inbox projection of at most 100 items, not execution authority. `requestRef` refers to exact approval content. After authorization, applications can read the corresponding `DurableAgentFrame.toolApprovalRequest()` through `EvidenceDocuments` and display it under product disclosure policy. Do not log frames, payloads or keys.
The kernel handles identical decision retries idempotently and rejects conflicting decisions. Outbox does not guarantee ordering; deduplicate events by ID.

An approval Gate may supply an absolute business deadline through `DurableToolAdmissionDecision.requireApproval(..., deadline)`.
If absent, first admission uses current time plus 24 hours. Take the earlier business and Run deadlines, round down to milliseconds, and freeze once into approval content, interaction and `toolApproval`'s `deadlineAt`. Recovery does not recalculate it.
Before reserving interaction and invoking Managed preparation, validate the final effective deadline through CF's `DurableScheduleTime.requireWaitDeadlineAt`. The current persistent range is `1000-01-01T00:00:00Z` to `9999-12-31T23:59:59.499Z`, inclusive.
An effective deadline outside that range terminates the original Tool batch with `HOST_FAILURE/tool-admission.invalid-deadline`.
Validation applies to the combined, aligned effective deadline. Even a business deadline of `Instant.MAX` is valid when bounded into range by a finite Run deadline.
Late decisions cannot bypass kernel expiration even when Inbox scanning is not running.

The kernel maps `WaitOutcome` into an INNER variable through `outcomeVariable`; it means only `COMPLETED` or `TIMED_OUT`.
During recovery the kernel writes the committed outcome after applying completion payload; it does not mean business approval or rejection.
Before Wait, Longo freezes business request identity and original deadline. Approval/question uses exact `requestRef`; each context/child controller round uses original load Effect ID as `waitRequestId`; child collect uses original prepare/tool Effect ID.
Notifications, wakeups and original receipts all validate this identity; two waits with identical controller state still have distinct request identities.
Agent first saves original decision, outcome and initial application observation time `observedAt`, then rereads the sole winning receipt before adoption and reduction.
`observedAt` is not CF Store's `resolvedAt` and does not readjudicate whether an old response was timely. Historical timely approval/question completion is verified from committed outcome, the same frozen request and deadline. New business deadlines use that application observation as their basis; actual Tool/Source dispatch still checks current authorization, cancellation and deadlines. Later Effects do not read original Wait metadata through implicit context.
Expiration governed by the Run deadline returns `LIMIT_REACHED/budget.duration`; expiration of business approval first returns `approval.expired`. Deadlines in the same millisecond are treated as Run-constrained.

### Child collect deadlines and recovery

Deadline eligibility for `child_collect` is determined by Longo's original delivery fact: parent authority has verified and retained complete child delivery, and its `DELIVERED Observation.observedAt` is **strictly before** the original `PreparedCollect.deadline`.
This time is taken from PostgreSQL `clock_timestamp()` while holding the parent authority lock, after verifying child terminal state and retaining delivery material. Observation, delivery link and original receipt commit together; rollback leaves no delivery fact. It is the decision time inside the original observation transaction, not its commit timestamp.
Child completion, network notification, CF Wait ending and subsequent Effect start cannot substitute for this time.

Original work's `delivery_ref` and `delivery_effect_id` are first written together and immutable. The latter locates the existing receipt exactly through original Run, `pg-child-observe` operation and original work request, validating DELIVERED status and original delivery digest. Do not query the latest observation or substitute current time for original time.
Retain the receipt for the same lifetime as original work/Turn. Missing, mismatching content or identity is an integrity error, not business expiration.

| Persistent fact | First collect decision |
| --- | --- |
| Original delivery observed before deadline; CF Wait completed | Collect original delivery |
| Original delivery observed before deadline; late notification causes CF Wait timeout | Still collect original delivery; CF TIMED_OUT remains unchanged |
| Original delivery observed at/after deadline, regardless of CF Wait's completion reason | Retain CHILD_SOURCE_UNAVAILABLE expiration decision |
| No original delivery; CF Wait timed out | Retain CHILD_SOURCE_UNAVAILABLE expiration decision |
| No original delivery or existing disposition, but CF Wait completed | Integrity error; refuse to guess source |
| Same collect Effect already decided | Reuse original decision; late delivery cannot reverse it |
| Original work has settlement, closure or cancel disposition | Preserve disposition; late recovery cannot adopt it again |

Database wall-clock observations may move backwards. If original delivery observation was already after deadline, even if CF later accepts completion under a regressed clock, the delivery is not business-eligible and returns expiration decision. COMPLETED cannot prove another business fact was timely.

This definition covers parent-retained delivery followed by late wakeup or recovery. A child Turn already terminal but not observed by parent is not timely delivery. CF Wait completion reason and Longo delivery eligibility are separate facts. Timeout payload remains empty, without reusing stale `childCollectWake`. `Collected.observedAt` remains the initial collect application observation time, separate from the original delivery observation used for deadline eligibility.

Collection returns accepted materials only. It does not establish adoption, increase Run/Tool budgets, extend deadlines or authorize new effects.
Original authority still verifies current permission, cancellation and later execution gates. These evidence and rules belong to Longo; CF's general Wait protocol need not carry child identity, business delivery time or adoption state.

Assembly supplies delivery and interaction-maintenance roles separately. After Host startup the maintenance role delivers durable expiration decisions; its scan only assists display and convergence.
The example above uses the same `inbox` for both roles. If delivery has authentication, routing or observation decorators, explicitly bind the maintenance role rather than expecting decorators to expose the underlying Inbox.
PostgreSQL Inbox handles at most 100 items per scan, freezing database cutoff and sorting upper bound per round. A decryption, parsing or cleanup failure retains that record and continues scanning. Database unavailability pauses on the current item until recovery. The cursor is only a reconstructable in-memory hint.
Monitor `interactionDeliveryHealthy()` and safe diagnostics `interactionDeliveryFailure()`; health returns only after a full error-free cycle. Diagnostics omit plaintext, Wait tokens and original exception messages. Also monitor upstream Operator Effect/Outbox/Run state; a damaged Inbox item cannot change kernel Wait expiration.
A custom ordinary `DurableOutboxSink` must provide durable reception, credential protection and convergence of product state.

`stop()` stops local node work acquisition and expiration delivery; `close()` closes resources created by the node.
DataSource, store, deployment source, Inbox and keys belong to the application, not Host.
Connection pools must supply auto-commit connections and bound connection acquisition, socket and network waits; SQL query timeout alone cannot bound pool waits. Synchronous Tool and external reconciliation adapters must respect deadline/interrupt.

## Storage and deployment constraints

- All Hosts sharing one Durable Store must use the same evidence domain, Inbox domain/keys and exact deployment resolver. A tenant label in Agent tables is not kernel multitenant isolation; separate trust domains use separate kernel storage domains.
- Content chunks are at most 256 KiB; logical evidence documents at most 128 MiB. Payload is structurally chunked, existing chunks reused; cache is not a source of truth.
- Before publishing an evidence reference validate expanded read budget; pack small array fragments and bounded scalar objects directly. Reads and writes are limited to 1 million logical JSON nodes and 128 levels of logical nesting, including inline values. Reuse bounded read cache only within the same authorized read scope; hits still count fully toward budgets of 200,000 chunk accesses, 256 MiB expanded chunk bytes and 128 reference-depth levels.
- Only confirmed results can produce receipts. Identical receipt repetition is idempotent; identity reuse and conflicting observations fail closed.
- Replaying a result receipt also validates its referenced Frame evidence. Missing payload or digest mismatch is not nonexecution and cannot justify redispatch.
- Application database roles should prohibit arbitrary modification of content/receipts. This module does not automatically clean Agent payloads and receipts. Never remove chunks still referenced by Runs/receipts. CF consumed Effect/Wait retention is independently configured; retaining a Run does not retain all its execution records. See [retention and failure domains](SAME_POSTGRESQL_PROFILE.md#retention-and-failure-domains).
- Fresh schemas are deployed directly. Retain exact artifacts until related active Runs end; this is recovery correctness, not historical API compatibility.
- No claim of database failover/PITR, external-resource fencing or completed 1000-turn load testing.

## Same-PostgreSQL Session profile

See the [same-PostgreSQL profile](SAME_POSTGRESQL_PROFILE.md) for explicitly deployed atomic admission, Session gate, accepted publication, projection and NO_SESSION path. This path reuses native CF Run. Original request receipt and Session settlement are separate; admitted facts are retained completely by default.
Only complete canonical frame schema 4 is currently used. Input selection, CF accepted execution state and Provider dispatch are each established by their own original facts. The profile also defines historical Child source verification and scope of a single native Effect observation.
See [PostgreSQL recovery drill](POSTGRES_RECOVERY_DRILL.md) for actual old-snapshot recovery, original-writer isolation and independent business watermark verification.

## Tool terminal contract

Local and Durable share result classification: STOP, UNKNOWN and Tool output rejection take precedence over `completesRun`.
An admitted successful completing Tool commits a plain-text final message, retains skipped results for remaining calls and invokes no further Provider. This is an explicit Tool completion boundary, outside model final-answer Gate/Agent outputSchema; the Tool's own output schema still applies. Resource content or oversized completion representations become explicit Tool failure, retaining complete Tool result without silently discarding resources.

STOP diagnostics are a separate nonempty bounded summary; multimodal results enter the Tool message unchanged.
Durable UNKNOWN still goes to native Effect recovery; do not bypass reconciliation to match Local terminal state.
Raw receipt stores adapter observation (which may include output-rejection handling); result receipt stores reduction result. Neither proves kernel Effect commit.

## Verification

After installing current upstream artifacts `compileflow-tbbpm`, `compileflow-durable-runtime`, `compileflow-durable-postgresql` and their reactor dependencies, run this single-database development verification from the repository:

```sh
./mvnw -Pcompileflow-durable -pl :longo-durable -am clean verify

export LONGO_DURABLE_TEST_URL=jdbc:postgresql://127.0.0.1:55439/compileflow_agent_test
export LONGO_DURABLE_TEST_USER=postgres
export LONGO_DURABLE_TEST_PASSWORD=your_test_database_password
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am clean verify
python3 scripts/test_verify_durable_conformance.py
```

Full release evidence follows the [paired upstream workflow](../../../.github/workflows/compileflow-upstream.yml). It requires a pinned upstream commit, separate databases for each contract and full reactor/profile and evidence verification.
Beyond the above configuration, the strict verifier requires these isolated database URLs:

- `LONGO_PROTOCOL_TEST_URL`, `LONGO_DURABLE_APPLICATION_TEST_URL`, `LONGO_SCOPED_TEST_URL`, `LONGO_ADMISSION_CRASH_TEST_URL`.
- `LONGO_MATERIAL_STORAGE_TEST_URL`, `LONGO_MANAGED_OBSERVATION_TEST_URL`, `LONGO_MANAGED_CONTROL_TEST_URL`.
- `LONGO_MANAGED_SESSION_UPDATE_TEST_URL`, `LONGO_MANAGED_TURN_PAUSE_TEST_URL`, `LONGO_MANAGED_RESULT_CONNECTION_TEST_URL`.
- `LONGO_MANAGED_TURN_PUBLICATION_TEST_URL`, `LONGO_MANAGED_CONNECTION_TEST_URL`.

Recovery drills also require `LONGO_RECOVERY_ADMIN_URL`, corresponding privileges and PostgreSQL tools. The independent Session integration-test database, `longo.test.postgres.*` system properties and all required reports follow that workflow. Skipped single-database development tests do not count as release passes.
For local reproduction of the full workflow, record `build_start=$(date +%s)` before the complete build, then run after all required reports are generated:

```sh
python3 scripts/verify-durable-conformance.py \
  --reports-not-before "$build_start" --output target/durable-conformance-evidence.json
```

Database tests must use isolated test databases. Default user is `postgres`, default password empty; configure explicitly with the variables above.
Ordinary Maven tests skip database tests without URLs. Strict evidence gates and upstream CI reject missing, stale, failed or skipped required cases and record paired CompileFlow JAR digests. Tests create independent external Tool ledgers and deliberately corrupt this run's evidence; never point URLs at production or shared business databases.

External conformance scenarios verify approval deadlines, forced process termination, external-write fault windows and JDBC receipt loss. Actual candidate execution results determine qualification.

## Product integration and acceptance boundaries

The first-party same-PostgreSQL application provides atomic admission, original request receipts and Session projection, as specified in the [same-PostgreSQL profile](SAME_POSTGRESQL_PROFILE.md). Business products still integrate these services with existing identity, authorization, approval and operations entry points.
The low-level fixed flow provides question Wait and original question/answer receipts. The current formal Session Interaction entry provides Tool approval; low-level question capability is not equivalent to completed Session ask-user/input product integration.
Actual workspace resource fencing, database failover fault matrices, long-term capacity and retention acceptance require deployment-specific evidence, not adapter tests. See [architecture](../../../docs/architecture/LONGO_ARCHITECTURE.md) for execution semantics.

## Optional same-database product contract and business recovery

[Same-PostgreSQL admission and Session projection](SAME_POSTGRESQL_PROFILE.md) provides original request receipt, atomic Run creation, accepted emission projection and terminal settlement. Host constructs `ScopedDurableAgentService` under authenticated scope, protecting queries, controls, decisions and projection together. It borrows existing services without starting a second executor. Browsers do not directly access unscoped lower-level services.

[Business recovery adapters](BUSINESS_RECOVERY.md) describes business keys, trusted proofs, final-argument authorization and actual finite-window boundaries. Capabilities are explicitly selected. Desktop SQLite admission is not claimed as a cross-PostgreSQL atomic transaction; existing correct local persistence contracts remain unchanged.
