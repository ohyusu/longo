# Longo capability composition and factual boundaries

English | [简体中文](CAPABILITY_COMPOSITION.zh.md)

Use this reference to choose a runtime and determine which optional capabilities can be enabled together.

## 1. Positioning and layers

CompileFlow records process execution, Effects, Waits, leases, recovery and termination. Longo implements the model/tool loop, approvals, sessions, context and child-result adoption. The application host binds actual resources, deployment qualification, permissions, transport and lifecycle. Longo Code uses those capabilities.

Local integration does not require CF. Managed uses the general kernel through the Longo–CF adapter. For an integration gap in an Agent feature, first locate its actual owner. CF does not own Agent-specific state or a second Agent fact store.

## 2. One format version, explicit capabilities

Each Session retains the effective profile chosen at creation. Its current schema is `cfa.effective-profile/1`, with these fields:

- `id`: `local-owner-session`, `pg-session` or `pg-trusted-write`.
- `capabilities`: a closed, immutable, duplicate-free set of capabilities sorted by enum name.
- `execution`, `guarantees`, `limits`, `retention`, `controlRecovery`, `formats`.
- Managed Context additionally includes complete `contextCapabilities` declaring actual policies by request kind / policyId.

The capability enum contains `BUSINESS_OPERATIONS`, `CHILD_SESSIONS`, `CONTEXT`, `MEMORY`, `REVIEWED_SKILLS`, `SESSION_FORKS`, `SESSION_UPDATES`, `TURN_PAUSE`, `TURN_PUBLICATION`, `WORKSPACE_OPERATIONS`.

Readers strictly validate field completeness, known capabilities, set uniqueness and order, and agreement between declarations and actual facts. Unknown fields, missing fields and values outside the contract are rejected. Reading neither fills in defaults nor grants permissions.

`EffectiveProfileContracts` derives the supported actions, guarantees and material formats from the selected profile and capabilities. Construction, composition and decoding all check the same relationships. Listing a guarantee or format does not enable a capability. An Offer advertises `id`, `capabilities` and `guarantees`; check the accepted CREATE receipt for the actual Session profile. An offer does not reserve capacity or authorize execution.

Composition returns a new immutable Value and recalculates the full canonical digest. Original Sessions, receipts and material references are not silently expanded or replaced; associations are verified against the original digest.

## 3. Actual dependencies and independent capabilities

| Capability | Currently permitted combinations and actual conditions |
| --- | --- |
| Session updates | Independently declare a positive update allowance. |
| Turn pause | Independently declare a positive pause allowance without requiring Updates. Pause remains bound to the original Turn, reason, command and recovery facts. |
| Parent Child | Does not require parent Session Updates, user Pause or advance foreground Publication. Local uses an independent child barrier; Managed uses the original child completion / settlement barrier. |
| Child target | Preserves the actual configuration and permission contract. The Local bridge reads the actual target configuration; Managed actually updates target RunLimits and pins the returned revision / digest into the child submission. Parent capability does not substitute for target qualification. |
| Memory / Session forks | Compose independently on supported execution branches; construction order does not enable other optional capabilities. |
| Reviewed skills / Turn publication | Both require a PostgreSQL execution branch; neither is supported by `local-owner-session`. Reviewed skill execution still requires actual qualification; declaring the capability does not grant it. |
| Managed Context | Currently requires Turn Publication. Normal Context controller shutdown reads foreground shutdown facts; without them it forms a lifecycle cycle with the original Run's termination wait. This follows from the mechanism, not numerical version ordering. |
| Summary / Retrieval | Declare the two preparations independently. Local `ContextOptions` may include Summary only or Retrieval only, with at least one declared and each retaining its own policy count, unique identities and deadline bounds. Managed Context may contain only SUMMARY policies; combining the two kinds in either order shares the same complete bounds, with multiple distinct policyIds per kind allowed. Repeated calls to the same-kind append helper, conflicting bounds or exceeding the total policy limit are rejected. |
| Workspace operations | Only the pg-session branch, with 1..8 approvals per Turn and complete material closure; actual Workspace binding and original approval facts are still checked by their owner. |
| Business operations | Only the pg-session branch, with 1..8 approvals per Turn; closure adds RESPOND, the original prepared-call guarantee and business materials. Mutually exclusive with WORKSPACE_OPERATIONS: one registered operation runtime owns a Session. Formal assembly still checks the original release target, adapter, approval, permanent receipt and independent runtime qualification. |

`withManagedSummaries(base, bounds, policyIds)` creates a Summary-only Context directly. `withManagedSummaries(base, policyIds)` inherits already declared Context bounds. Retrieval and Summary composition use the same typed policy owner, not a second registry or executor.

When only one preparation is declared, the other registry is explicitly empty. Requests missing an exact kind / policyId are rejected before policy authorization callbacks, model calls or source I/O. Unaccepted commands or materials are not retained; there is no default-policy fallback.

## 4. Budget source and capacity formula

Read the original run budget from the admitted execution, even when Session Updates is disabled.

Managed Child tool / Provider provenance queries and Summary shared-model accounting bindings read `runLimits` from the same original execution frame. The frame is verified against the complete original SUBMIT limits in `origin → PostgresSessionConfigurations.verifyRun`; the original deadline remains. Neither current Session configuration nor current defaults can replace it, and retries cannot allocate a larger budget to already-occurring execution.

A Session accepts at most 1,024 lifetime Turns under `local-owner-session`, or 65,536 under either PostgreSQL profile. Its queued-Turn limit cannot exceed the smaller of its accepted-Turn limit and 1,024. These are engineering ceilings, not default allowances; a configured profile can set lower limits. Each Profile validates Session command capacity exactly:

```text
2 × maxAcceptedTurns
+ maxExtraCancelCommands
+ maxAcceptedTurns × maxInteractionsPerTurn
+ 2
+ maxSessionUpdates
+ 2 × maxSessionPauseCauses
+ 2 × maxChildGoals
+ Memory(maxContributions + maxSourceRevocations)
+ 2 × Context(maxPreparations)
```

Undeclared capabilities contribute 0. All multiplication and addition check overflow. All twelve Session count fields are present; disabled Updates / Pause / Child allowances are explicitly 0.

`restrictSessionLimits` only narrows original turns / queue / input limits. It preserves other capabilities, original execution domain, qualification reference, materials and policies, and recalculates capacity. Actual admission and qualification remain with the original owner.

### 4.1 Summary source window and final model input

`RunLimits.maxInputMessages` bounds each complete final Provider request, including SYSTEM, adopted Context and current user input. The original history window needed to validate a Summary has an independent existing engineering bound. Do not first trim that window using a smaller final message budget and then require the Summary to match the altered prefix.

Only when the current SUBMIT explicitly selects a Summary does the history owner preserve the complete contiguous facts from the Summary's original input window to the selected current history boundary. Local recovers the original raw window from Session facts using the original Step's kept / omitted identities and digest, then matches each entry during the next bounded read. Managed reads the window from the original SUBMIT, Summary source cut, Step proof and input frame, then matches entries against bounded canonical history for the same Session / horizon. Earlier history cannot be inserted before the Summary; a stored Summary or prefix cannot stand in for history facts missing from the read.

Reject adoption when the original window is missing, changed, noncontiguous or beyond the read limit. Existing recovery and fact validation for unclosed Tools still run first. Original omission, source availability and permission, Context revision CAS, full prefix validation and final message, character, token and cost budgets remain with their original owner. If compression still exceeds limits, reject before Provider I/O rather than silently discarding current input or increasing the original budget. Runs not selecting Summary and Retrieval retain normal history-tail selection.

When an accepted Managed SUBMIT is definitively unable to select its original Summary window on a valid canonical snapshot, the original Session Authority must terminate it as FAILED through the existing Turn lifecycle, preserving the original admission receipt without creating a Run or Provider call. The transaction verifies the original command and current Session head / revision captured by the candidate. An explicitly selected older history horizon is still checked against the original request, not incorrectly required to equal the latest head. Original deadline, cancellation and an already BOUND or TERMINAL winner are not overwritten. Database read, original proof and digest integrity failures retain their actual failure classification rather than being disguised as request rejection. Absence of a caller deadline must not leave a definitive source mismatch queued indefinitely.

## 5. Host configuration

Author entry points and current prerequisites are below. A capability declaration does not substitute for actual runtime materials and qualification.

| Entry point | Current supported scope | Actual prerequisites |
| --- | --- | --- |
| SDK / Local Harness | Embedded model/tool loop, in-process Session; compose capabilities with selected adapters | JDK 17+; no CF or Managed Service required. |
| Standalone Managed READ application | Public `ManagedApplicationFactory`; static published materials and online Java READ callbacks under the original fixed resource contract | Publication and runtime entry points require JDK 21+; prepare CF, PostgreSQL, Release and durable execution domain; online resources need current enterprise permission; formal Reviewed assembly still checks original runtime qualification. |
| Standalone Managed business WRITE application | `BusinessWrite` declaration of the same `ManagedApplicationFactory` and original `ManagedBusinessAdapter`; `businessAssembly` assembles `PostgresManagedBusinessRuntime` | JDK 21+; pg-session / BUSINESS_OPERATIONS, original fixed online resource and permanent receipt contract, current business permission, actual measurement and independent ACTIVE qualification. Current public publication entry point rejects mixing with Context, Child, Reviewed Skills or explicit Managed model accounting declarations. |
| First-party Managed Workspace | Fixed Workspace write materials, approval, original operation receipt and recovery closure | Workspace runtime verifies actual resources and execution materials; mutually exclusive with Business operations. Capability declaration does not establish production qualification. |
| First-party fixed Refund reference entry point | PG_REFUND_EXACT-specific SQL, approval, original target receipt and recovery closure | Orders starter is explicitly PREVIEW. Its INTEGRATION_TEST_ONLY evidence does not grant production LIVE or replace the general Business application's original target contract. |
| Current Managed Code product and Git resource worker | Same-machine product assembly and constrained Git operations | Managed main process requires JDK 21+; the Git resource worker launch gate strictly requires JDK 17, separately configured with `worker.jdkHome`. |

Current Managed Code configuration requires a numeric loopback HTTP endpoint with explicit port and verifies that Product, Service and worker share the same normalized `user.home`. These conditions belong to this product assembly, not CF, the Local SDK or every Managed Service deployment. A Java 17 compile target does not waive runtime prerequisites for actual publication. Acceptance should separately record the compilation JVM, main-process JVM and worker JVM.

See the [standalone READ application](../../examples/managed-application-standalone/README.md), [general business WRITE consumer](../../examples/campaign-publish-consumer/MANAGED.md) and [Service assembly](../../services/longo-service/README.md). Runtime gates are verified by [`ManagedSessionProductHost`](../../product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/ManagedSessionProductHost.java), [`ManagedProductConfiguration`](../../product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/ManagedProductConfiguration.java) and [`GitResourceWorkerMain`](../../product/longo-product-host/src/main/java/io/github/ohyusu/longo/producthost/session/GitResourceWorkerMain.java). Current support is bounded by this table and the actual assembly.

The current READ starter's Host configuration accepts only the complete current shape of `cfa.managed-read-host/v1`. `sessionControls`, `sessionForks` and `children` are closed optional declarations from which the Host determines enabled capabilities. This READ configuration does not implicitly switch to Business or Workspace write assembly.

The two `sessionControls` fields are canonical string counts: Updates 0..65536, Pause 0..1024. Only positive allowances enable their capabilities. Omit the declaration if both are 0; an explicit 0/0 object is rejected. Fork does not require controls.

The current first-party Child Host assembles parent Session and target separately. Optional controls and Fork apply only to the parent; without them the parent has only Child capability. The target independently has Publication and an Updates allowance of 1 for initial configuration of each new Child link. The parent Child admission transaction first retains the original link without executing target commands. A later existing PostgreSQL Child dispatch transaction uses the same Connection for target CREATE, initial UPDATE, first SUBMIT and persistence of link/work/dispatch evidence. Atomicity is limited to the dispatch stage of the same actual transaction source; it does not span the earlier parent admission transaction. Later goals reuse the configuration. If revision, digest or complete RunLimits differ, the original owner rejects continuation; a second update cannot replace the original facts. This is the starter's minimal target declaration for the existing link protocol. Independent configuration, permission and qualification checks for direct target registration remain unchanged.

### 5.1 Enterprise adoption and original facts

The [enterprise adoption guide](ENTERPRISE_ADOPTION.md) combines existing identity, online business resources, default model preview and original-outcome reconciliation. `ManagedApplicationAccess` does not own a user directory or authorization cache; current permission of the original stable owner, online resource READ permission and administrative identity are supplied separately. Online resources use explicit kind and fixed authority/account/namespace/resourceId. Arguments cannot select a different target.

Result dispatch, original observation retention, subsequent adoption and content disclosure are separate boundaries. Online READ adoption reuses the original receipt and Step-source proof; history and model preview reuse the current resource disclosure gate. Default preview is a bounded in-memory display, not a receipt for Turn completion or continued execution. State lookup and business content permissions may be decided separately.

`ManagedAgentService.operations(...)` borrows the assembled domain's original operator/recovery without creating a second Host. `DurableOperationsHttpHandler` can be mounted at an administrative entry point behind an existing gateway. Reconciliation submits the original Effect result using the original final call, original binding and actual business proof. A lost HTTP response does not prove noncommit; cancellation is not reopened. Any third-party WRITE target contract and publication qualification must still be established independently.

## 6. Original external effects and cancellation

When verifying a trusted write, check the actual execution contract and original digest. Preserve the associations among actor, binding, release, request, policy, approval and result. Optional capabilities do not change those identities.

The CI reference adapter checks whether the original CF Run has a stop intent even after a status query fails. Only when that original intent exists does it request independent cancellation using the original operation key, input and stopIntent. Only an explicit terminal response from cancellation or query settles the original Effect. Query failure cannot be interpreted as successful cancellation. Preserve the original UNKNOWN diagnostic; do not create a new Effect or submit a business call.

## 7. Verification boundaries

Verify implementation correctness, fault convergence, integration cost and real task quality separately. Reuse [Coding / Cost / Causal / Chaos evaluation](EVALUATION_BASELINE.md) rather than creating a parallel scoring system.

Summary, retry, Memory maintenance and readback count toward total same-task cost. Test count does not replace task success rate, false rejection rate, total cost or latency. Cross-framework comparisons must freeze both sides' artifacts and common oracle. Acceptance or rejection of one input shape cannot establish overall superiority.
