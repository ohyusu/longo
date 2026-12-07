# Longo Durable implementation and evidence

English | [简体中文](DURABLE_CONFORMANCE.zh.md)

> Status: Developer Preview. Real PostgreSQL fault matrices verify the Agent facade. Product admission, logical workspace occupancy and historical deployment retention still require independent closure.

## 1. Execution protocol

All Agent, Prompt, Model, Tool, Harness composition and `RunLimits` share one stable protocol:

```text
ProcessDefinition.Classpath
  = durable-agent
  @ META-INF/longo/processes/durable-agent.tbbpm.xml
PreparedStart
  = same bundled source, pinned as ProcessDefinition.Inline

Run input
  = compact continuation referencing content-addressed evidence
Evidence
  = bindingDigest + immutable RunLimits/deadline + portable Agent causal state

Step
  = dynamic composition before admission
  -> one immutable HarnessStepSnapshot

Tool occurrence
  = one generic Effect
  + occurrence-frozen EffectRecoveryPlan
```

The bundled process uses CompileFlow's Local definition protocol. Start atomically resolves the classpath source and registers an exact stored Process by definition digest. Source semantic changes naturally create a new durable process identity without inventing a `ProcessRef.Version`. Only processes independently published to a managed catalog use Version/Alias. Prompt, Tool inventory, Model, limits and current JVM publication are not Process definition identity.

The current Durable strict profile requires `while` to be statically provably bounded in Process source. Outer Agent loop `maxIterations=4096` and batch Tool loop `maxIterations=65536` match global hard limits of public `RunLimits`. Tool admission loop `maxIterations=131072` covers at most one policy Effect plus one approval Wait resume per Tool. The durable reducer enforces smaller per-invocation limits; structural bounds do not replace invocation budgets.

A CompileFlow Local definition Run uses `processVersion=null` in generic `ProcessRunView` to mean no managed-catalog version attribution. Agent never reads that field to determine semantics. Ordinary Start resolves classpath, freezes startup verification and submits the same bundled source. Recovery authority is CompileFlow's committed `processId`/continuation; application execution authority is binding digest in the Frame.

## 2. Single execution path

```text
prepareStep (replayable)
  -> materializeStep (Effect/manual)
  -> admitStep (replayable)
  -> resolveProviderRecoveryPlan (replayable)
  -> providerTurn (Effect/occurrence-frozen plan)
  -> AgentCausalReducer
     -> final candidate
        -> finalizationEffect (Effect/manual)
        -> reduceFinalization (replayable)
           -> ACCEPT / CONTINUE / REJECT
     -> prepareToolBatch (replayable; no Host gate means no Effect)
        -> toolAdmissionLoop (bounded)
           -> admitToolBatch (one Effect/manual per executable call)
           -> REQUIRE_APPROVAL
              -> toolApproval (CompileFlow Wait; no Effect lease)
              -> applyToolApproval (replayable typed completion)
     -> prepareTool
        -> resolveRecoveryPlan (replayable)
        -> executeTool (one generic Effect)
        -> acceptTool
           -> ordinary continuation / STOP / explicit Tool completion
  -> next Step
```

Local and Durable share `AgentCausalReducer`. Harness completes Context, Tool exposure, projection, Model selection and options inside a package-private `StepDraft`, then constructs exactly one immutable `HarnessStepSnapshot`. Admission can accept or reject this exact snapshot, not rewrite it.

## 3. Effect recovery ownership

Agent defines no second recovery policy. Both `DurableModelBinding` and `DurableToolBinding` directly hold CompileFlow `EffectRecoveryPlan`. Before issuing a Provider/Tool occurrence, the stable Process writes the exact binding's closed plan into Process state; the generic Effect reads it through `recoveryPlanVariable`. CompileFlow commits and persists it with the occurrence. Workers execute only the frozen plan in the Store claim, without reconsulting current deployment. All bindings default to `MANUAL`; only an explicit stable idempotency adapter or reconcile proof adapter permits `RETRY/RECONCILE`.

Provider and Tool each have exactly one static `reconcileAction` capability. When the current plan selects `RECONCILE` but the binding lacks a reconciler, deployment construction fails closed.

## 4. Historical deployment binding

`DurableAgentDeploymentSource` resolves historical semantic capability deployment only through strongly typed `DurableAgentBindingDigest`. Binding digest includes Agent contract, Harness semantic capability digest, exact Model/Tool contract, implementation identity and recovery contract, Host policy implementation/configuration digest and Host-supplied application deployment artifact digest. JVM runtime generation is diagnostic provenance only. A later generation can recover a historical Run only if the same semantic binding and application artifact are still resolvable, not by substituting a same-named gate/provider.

Current authorization, credentials and sandbox permissions are rechecked at each actual dispatch boundary. A historical Snapshot is not an authorization ticket.

## 5. Product API

- `DurableAgentActionBridge(source)`: serves the bundled Process under fixed bean name `compileflowDurableAgentActions`.
- `DurableAgentService`: allocates one UUID scalar used as both `RunId` and `ProcessRunId`.
- `DurableAgentResult`: distinguishes Agent terminal, Process infrastructure failure, cancel, active and not-found.

Start passes the bundled explicit `ProcessDefinition` directly to current `DurableProcessService`. Process registration, exact binding and Run admission belong to the same mutation; there is no split preregistration protocol.

Callers may preallocate `RunId`. On uncertain Start response, query the same ID, never allocate a second logical Run. It is occurrence identity/recovery handle, not a general business idempotency key.

`prepare` produces a persistable `DurableAgentPreparedStart` freezing first admission time, deadline, historical binding, application artifact digest, bundled process source digest and complete initial evidence reference. `start(prepared)` does not reselect the budget start. Preparation creates no Process and calls no external capabilities. Product must first atomically save the admission identity and this value and treat unstarted initial evidence as a retention root. An empty Run query cannot distinguish never created from already cleaned up; only when Product proves unchanged storage generation and retention window can it continue the same start. Application artifact validation protects frozen startup only, not existing Run worker deployment or historical capability resolution.

Finalization gate itself does not enter Frame. `reduceProvider` freezes only candidates that pass local schema/state validation. `finalizationEffect` invokes the historical deployment's gate and persists only its closed decision. `reduceFinalization` deterministically applies `ACCEPT/CONTINUE/REJECT` without I/O. Failure or timeout does not fabricate a decision. `CONTINUE` commits candidate and Runtime-owned feedback and returns to a clean next Step.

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
