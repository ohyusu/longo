# Longo Durable implementation and evidence

English | [简体中文](DURABLE_CONFORMANCE.zh.md)

> Status: Developer Preview. Real PostgreSQL fault matrices verify the Agent facade. Product admission, logical workspace occupancy and historical deployment retention still require independent closure.

## 1. Execution protocol

The current Durable execution protocol carries the original Agent, Prompt, Model, Tool, Harness composition and `RunLimits` bindings:

```text
Plain: durable-agent.tbbpm.xml
Managed: durable-agent-managed-v1.tbbpm.xml
  -> compact DurableAgentContinuation (runId, frameRef, route, recoveryPlan, interaction)
  -> retained DurableAgentFrame (schema 4, binding, budget, state and observations)
  -> historical deployment resolved by binding digest
```

The plain definition also serves Managed Sessions without Context or Child controllers. The three-branch Managed definition is selected only when at least one of those controllers is enabled in the original Session profile; disabled branches do not acquire a controller origin. Both bundled definitions use CompileFlow's Local definition protocol. Ordinary start resolves the classpath definition; prepared start uses its exact Inline source. A semantic source change produces a new definition digest. Only independently published managed-catalog processes use Version/Alias. `processVersion=null` means no managed-catalog version; it does not select Agent behavior.

Plain's agentLoop and Managed's agentLoop, contextLoop and childLoop each have `maxIterations=262144`. These limits count flow iterations, not model turns or tool calls. `RunLimits` separately caps provider turns at 4,096 and tool calls at 65,536, with lower invocation-specific limits enforced during execution.

CompileFlow retains the process position and continuation; Longo resolves the original deployment using the Frame's binding digest. See the [Plain definition](../../integrations/compileflow/longo-durable/src/main/resources/META-INF/longo/processes/durable-agent.tbbpm.xml) and [Managed definition](../../integrations/compileflow/longo-durable/src/main/resources/META-INF/longo/processes/durable-agent-managed-v1.tbbpm.xml).

## 2. Single execution path

```text
agentLoop (maxIterations=262144, until route == DONE)
  -> projectSession (Effect, bounded retry)
  -> recovery (replayable: read continuation.recoveryPlan)
  -> route
     STEP         -> materialize (Effect)
     PROVIDER     -> provider (Effect)
     ADMISSION    -> admission (Effect)
     APPROVAL     -> toolApproval (Wait) -> applyApproval (Effect)
     QUESTION     -> userQuestion (Wait) -> applyQuestion (Effect)
     TOOL         -> tool (Effect)
     FINALIZATION -> finalization (Effect)
  -> next iteration
DONE -> finish (Effect, bounded retry)
```

The diagram shows the Plain foreground routes, omitting the variable reset and deadline preparation before waits. Managed adds optional Context and Child controllers and the dedicated Child collection path. Model/tool preparation, validation and pure state reduction occur inside `DurableAgentProcessActions`, not as separate XML actions for every calculation. Local and Durable share `AgentCausalReducer`; Harness constructs an immutable step snapshot that admission can accept or reject, not rewrite.

## 3. Effect recovery ownership

Model and tool bindings hold CompileFlow `EffectRecoveryPlan` values. The next operation's plan is retained in the continuation. The recovery Action reads it, and the native Effect freezes it through `recoveryPlanVariable`. Recovery uses the stored plan rather than the current deployment's configuration.

Bindings default to MANUAL, but Longo maps this policy to receipt-only reconciliation. Materialization, admission and finalization also use receipt recovery: up to three reconciliation attempts, 100 ms delay and a 30-second recovery duration. If the original result is available, reduce it; otherwise preserve uncertainty without redispatching external work. Explicit RETRY/RECONCILE bindings permit only their configured recovery behavior. A RECONCILE binding requires its corresponding reconciler.

See [DurableAgentProcessActions](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/runtime/DurableAgentProcessActions.java).

## 4. Historical deployment binding

`DurableAgentDeploymentSource` resolves historical semantic capability deployment only through strongly typed `DurableAgentBindingDigest`. Binding digest includes Agent contract, Harness semantic capability digest, exact Model/Tool contract, implementation identity and recovery contract, Host policy implementation/configuration digest and Host-supplied application deployment artifact digest. JVM runtime generation is diagnostic provenance only. A later generation can recover a historical Run only if the same semantic binding and application artifact are still resolvable, not by substituting a same-named gate/provider.

Current authorization, credentials and sandbox permissions are rechecked at each actual dispatch boundary. A historical Snapshot is not an authorization ticket.

## 5. Product API

- `DurableAgentProcessActions`: the Host assembles the fixed bean `compileflowDurableAgentActions` used by the bundled definitions.
- `DurableAgentService`: allocates one UUID scalar used as both `RunId` and `ProcessRunId`.
- `DurableAgentResult`: distinguishes Agent terminal, Process infrastructure failure, cancel, active and not-found.

Start passes the bundled explicit `ProcessDefinition` directly to current `DurableProcessService`. Process registration, exact binding and Run admission belong to the same mutation; there is no split preregistration protocol.

Callers may preallocate `RunId`. On uncertain Start response, query the same ID, never allocate a second logical Run. It is occurrence identity/recovery handle, not a general business idempotency key.

`prepare` produces a persistable `DurableAgentPreparedStart` freezing first admission time, deadline, historical binding, application artifact digest, bundled process source digest and complete initial evidence reference. `start(prepared)` does not reselect the budget start. Preparation creates no Process and calls no external capabilities. Product must first atomically save the admission identity and this value and treat unstarted initial evidence as a retention root. An empty Run query cannot distinguish never created from already cleaned up; only when Product proves unchanged storage generation and retention window can it continue the same start. Application artifact validation protects frozen startup only, not existing Run worker deployment or historical capability resolution.

The Frame does not store the finalization gate itself. `reduceProvider` retains a locally validated candidate. The `finalization` Effect invokes the historical gate and saves the decision; `reduceFinalization` applies ACCEPT, CONTINUE or REJECT. `reconcileFinalization` reads retained evidence rather than invoking the gate again. Absence of a decision is not approval. CONTINUE retains the candidate and runtime feedback before the next step.

A successful `completesRun` Tool is another existing explicit completion contract: validate that Tool's own output, then reduce STOP or successful completion; fill subsequent skipped results in the same batch and commit final message with stable identity. It invokes neither Provider again, model FinalizationGate nor Agent output schema. Local and Durable share pure result classification. Multimodal STOP preserves the original Tool result; terminal diagnosis uses a bounded nonempty summary. Non-pure-text completion output produces deterministic Tool failure rather than a conversion exception before message commit.

Tool policy gate has three closed states: `ACCEPT / REJECT / REQUIRE_APPROVAL`. The first two commit in a bounded Effect; the third freezes only exact Tool call, policy, reason and deadline before entering bundled Process `toolApproval` Wait. `DurableAgentWaitDescriptionProvider` sends the frozen request as `WAIT_COMMITTED` attributes to authenticated Outbox. Product must protect the raw `WaitToken`; external UI holds only its own interaction id. `DurableAgentService.completeApproval` submits `APPROVED / REJECTED / EXPIRED` and actor/reason with the one-shot token. No Tool Effect is issued before approval; rejection or expiry fails closed. Host registers `DurableAgentWaitDescriptionProvider` as CompileFlow's `DurableWaitDescriptionProvider`; if other Wait providers exist, compose through its fallback constructor instead of creating a second Wait registry. Ordinary Local `ToolAdmissionGate` adapts only ACCEPT/REJECT; it does not wait for a person inside an Effect.

## 6. Real database and fault acceptance

Use a dedicated test PostgreSQL instance and build in the Maven repository paired with current CF source. Database environment variables and independent database requirements follow CI configuration and release verification scripts. Never point them at a production database.

```bash
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am test
```

Run the evidence fault matrix separately:

```bash
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=DurableAgentEvidenceFaultConformanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

This matrix requires explicit `LONGO_DURABLE_TEST_URL` and a test role permitted to create test databases. It first migrates a dedicated template database that executes no tasks; each parameterized case creates an independent database from the template. Child JVM, original Host and recovery Host use the same database, while cases do not share CF Claim space. Normal cleanup deletes only the case-created database after confirming Worker exit and retaining test evidence; it does not force-disconnect active connections. The test instance must be independent, never borrowed from production. The fixed 150 ms stop budget applies only to deliberately blocked Worker tests; other tests use normal Runtime shutdown configuration.

The evidence fault matrix contains 36 cases, including tests independently verifying that fault injection actually occurs after COMMIT, across both COMPILED and INTERPRETED modes: process exit between external success and raw/result receipt, lost commit acknowledgment, missing/corrupt receipt and original content recovery, original lease expiry, bounded retry after known nonexecution, temporarily unobservable UNKNOWN, and preservation of original execution facts during Worker shutdown.

Full acceptance also covers Agent facade, interaction deadlines, Tool results, frozen start, Session, admission transactions, product and business recovery. `scripts/verify-durable-conformance.py` checks each required test method and parameter instance, report freshness, zero failures/errors/skips and paired CF artifact identity. Matrix definitions, old logs or static scans alone cannot prove a current candidate passed.

## 7. Scope of proof

These tests prove their corresponding original facts and interleavings, not every possible lease loss, network partition or reconcile race. Actual product integration still must verify deployment registration, execution-domain isolation, evidence retention, capacity, operations and recovery. New conclusions must be tied to actual test reports, source and artifacts rather than substituting more Kernel states, tables or generic registries for acceptance.
