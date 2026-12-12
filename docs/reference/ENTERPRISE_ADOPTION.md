# Agent integration into existing enterprise systems

English | [简体中文](ENTERPRISE_ADOPTION.zh.md)

This document explains how Java applications integrate an Agent. See [release criteria](RELEASE_CRITERIA.md) for module publication scope and prerequisites.

## 1. Integration goals and division of responsibilities

Teams with existing Java business logic, login, gateway, approval, release and monitoring systems should be able to add a small amount of adapter code for an Agent with an explicit resource scope, and let business and operations staff handle exceptions through their established entry points. Acceptance requires the complete business path and exception handling to close; one model response is insufficient.

| Existing system | Application supplies | Longo / CF owns |
| --- | --- | --- |
| Login and identity | Gateway-verified credentials, stable actor and current permission | Verify original identity at each request and important execution boundary; no second user or role store |
| Java business API | Original-version bounded READ callback or business write adapter with original-operation lookup contract; fixed resource and parameter contract | Pin original Release, target and final call; retain observations, business receipts and adoption facts |
| Resource permissions | Current user's access decision for declared business scope; row-level visibility in business API | Check dispatch, adoption, historical content and preview disclosure separately |
| Approval | Existing approval entry point and identity; submit decision against original Interaction / Effect | Bind approval to original final intent; never derive approval from role or model text |
| Publication | Verified artifacts, configuration, credential references, runtime materials and qualification | Original Release validation, admission and execution qualification; no replacement with latest same-named implementation |
| Operations and tickets | Business record for original Run, read-only lookup of original receipt, current resource policy, audit sink | Original Run / Effect query, original call inspection and reconciliation; no repeat dispatch |
| Monitoring | Existing OTel / metrics / logging / alert receivers | Existing event and metric contracts; business success still requires target business proof |

CF retains general execution, leases, Effect resolution and termination facts. Longo retains model loops, Tool intent, Session, result adoption and context facts. The Host composes enterprise identity, resources, versions, transport and lifecycle into these two layers.

## 2. Start with a real Java READ operation

The complete standalone consumer is [Enterprise READ](../../examples/enterprise-read-standalone/README.md), with no repository parent POM. Its factory, HTTP business interface, verification entry point and Reviewed assembly class provide a compilable path.

Verify runtime requirements for each specific entry point. A platform JAR compiled for Java 17 does not mean every application publication entry point runs on Java 17. The current `ApplicationPublication` platform contract requires Java feature level at least 21. Prepare and record the actual measured runtime and preserve original qualification checks. Other standalone entry points retain their own minimum versions and pairing requirements.

Business authors mainly do four things:

1. **Publish the application definition.** Declare model, tool input schema, limits, resources and logical credentials; prepare the implementation and original ordered JAR closure as a Release.
2. **Supply a real Java callback.** `OnlineReader` can call an existing HTTP, RPC or database layer. It receives trusted original Session/Run/Turn, current stable user and fixed resource; the model supplies tool arguments only.
3. **Connect current identity and resource permissions.** Implement `ManagedApplicationAccess` to adapt existing identity and policy interfaces to current decisions. When injecting this interface, omit static `auth` from configuration so that two identity sources do not operate simultaneously.
4. **Compose the existing service lifecycle.** Use `ManagedAgentService.assemble(...)` to assemble the domain and borrow the existing gateway, HTTP container and audit sink. Sessions needing durable recovery use Managed; purely in-process business execution can use Local.

Use `drain()` for a temporary stop: it closes the new-write gate and stops owned workers without cancelling business Runs. Already authorized admission may finish, and authorized reads and original-result reconciliation remain available in `DRAINING` and `DRAINED`. After a successful drain, `start()` can restart the same service. Use `close()` for permanent shutdown; closing immediately rejects new requests and restart. First confirm the delivery scheduler and original workers have exited within existing budgets, then close their transaction entry points and model-progress dependencies. Timeout or interruption retains the same non-exited resources. Keep the original service object, unblock it and close that same object again rather than assembling a replacement. Borrowed data sources, models and other dependencies remain owned by the enterprise application; release them only after confirming the original application has fully exited. This ordering covers the formally owned Managed path. Callers directly borrowing lower-level CF objects still follow their own lifecycles.

`OnlineResource` identifies resource kind, authority, account, namespace, resourceId and credential reference. Tenant/application come from a trusted Host domain. Model arguments cannot change these targets; `kind` is not authorization either. The current general READ contract uses finite explicit business resource scopes and cannot describe coarse permission on a global data source as arbitrary row-level authorization. Business APIs must still restrict actual data by trusted user.

The HTTP callback uses one absolute budget covering credential resolution, request dispatch and complete body receipt. Credential resolvers must themselves be bounded. Synchronous resolution consumes the original budget; do not dispatch if it is exhausted when resolution ends. The example waits within bounds for full completion of the same `sendAsync` future, using the earlier of original absolute deadline and declared window, and rechecks cancellation and remaining budget before dispatch. Response headers or first byte do not end that waiting limit. This mechanism does not promise preemption of arbitrary blocking Java credential callbacks. On post-dispatch timeout or interruption, cancel the original future, preserve interruption and return `UNKNOWN / STOP` without automatic resend. If already cancelled or expired before the call, do not dispatch. The body remains byte-bounded. Standalone `EnterpriseReadHttpVerification` covers normal responses, stalled body, interruption, oversize and pre-dispatch rejection.

`authenticate` handles the current request; `currentOwner` checks the original stable owner at recovery and background boundaries without relying on the original token being valid forever; `permitsRead` denies by default. Administrative identity and Child owner are independent. Permission callbacks may run at the original database transaction boundary, so must be bounded and avoid blocking remote network calls. Enterprise policy distribution and freshness contracts remain with the existing identity system.

## 3. Original observation, adoption and disclosure

These three easily confused actions have different responsibilities:

| Action | Question answered | Behavior after revocation |
| --- | --- | --- |
| Observe an external result | What did the original call actually return? | The actual result that occurred remains the original observation; do not falsify it as non-execution |
| Adopt a result | Can the current run pass the result to a subsequent model or step? | The original choice records STOP; later restored permission does not rewrite it |
| Disclose content | Can the current viewer see the original output and its derivatives? | Deny historical content, cached pages and model previews under current resource permissions |

Online READ reuses the original Step-source adoption proof and original receipt selection transaction. Historical disclosure checks the target using the resource contract retained in the original Session; it must not reconstruct old-result resource identity from the current new factory. Orders and other business resources retain their explicit original contracts.

If original code or materials are missing, recovery must locate the original version. When deploying a new version, retain original artifacts and runtime capacity needed for ongoing work. After the original JAR closure changes, do not modify the old bundle digest to manufacture successful recovery. Controlled regression of a new artifact and actual execution of an old artifact are different evidence.

## 4. Progress and controls in business pages

The default Managed assembly provides a bounded model preview. Java clients read it through `SessionHandle.modelProgress(turn)` or the HTTP route below. The TypeScript App client and Web interface use the `turn/modelProgress` App Protocol method for the same typed observation:

`GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress`

Preview contains only output text, original observation identity, sequence, truncation and closure markers. It contains no Provider attributes, credentials, Tool argument drafts or continuation cursor. Preview closure does not mean Turn completion. The original Turn, receipt and historical output determine final result and termination.

Preview cache is bounded in memory per execution domain; assemble the default observer only when no author observer is configured, and do not write each token to the database. Each read rechecks current identity, original Turn ownership and original business resource disclosure rights before and after reading. Status reads can remain available when content is temporarily unavailable. The page clears stale previews on absence, read failure, task switching or termination, advancing the original observation generation to invalidate earlier in-flight responses. Later restoration of state metadata does not readmit stale content; the next read must obtain a new current observation.

First-party `SessionHttpServer` reserves bounded HTTP execution capacity separately for ordinary requests, control commands and recovery observation of original objects. Cancellation, pause, resume and interaction decisions use the control pool. Original command receipts, Turn/pause/Interaction state and original Context/Child work queries use the recovery observation pool, as do administrative command receipts, current admission policy and execution qualification of original Releases. Control and recovery observation pools each have 2 workers and 8 queued requests; ordinary requests use capacity configured at assembly. When ordinary requests saturate their HTTP workers, control commands and recovery observations retain their own bounded delivery capacity; slow recovery queries do not occupy cancellation threads.

This isolation covers HTTP request delivery. All three classes still share ingress, authentication and downstream authority/database dependencies. Session snapshot aggregation, pagination, materials, events, model content and Release dependency scans continue using ordinary capacity. Overload before entering authority must not fabricate an admission receipt. A disconnected connection does not automatically redispatch, cancel or retry a business operation that has entered authority. The gateway must still limit headers, body, response and connections, and provide [handling capacity](DURABLE_OPERATIONS.md#22-preserving-operations-access-during-drain-and-overload) for separately mounted reconciliation endpoints.

## 5. Mount reconciliation on the established enterprise entry point

The [original business outcome reconciliation guide](DURABLE_OPERATIONS.md) provides the complete HTTP, permission, receipt and UI contract. Use the already assembled, running Managed service rather than assembling another service for the operations endpoint:

```java
var operations = service.operations(
        trustedDomain, currentRunAndResourceAccess, originalVersionProofs, existingAudit);
existingHttpServer.createContext("/agent-operations",
        new DurableOperationsHttpHandler(
                operations, currentManagementIdentity,
                "/agent-operations", publicOrigin));
```

Here `trustedDomain` comes from application configuration, not the browser. Spring, RPC or existing Servlet layers can call `DurableAgentOperations` directly; there is no need for a second Host. Default `ManagedServiceMain` does not implicitly expose administrative reconciliation routes. Applications must explicitly mount them on the established enterprise entry point.

Configure `publicOrigin` as the enterprise endpoint's HTTP(S) origin without path, query, fragment or user credentials. The endpoint normalizes host case according to browser origin rules and omits default 80/443 ports. Do not append a trailing slash to `publicOrigin`; it would be a path. Different scheme, host or nondefault port remains a distinct origin; an explicit port outside 1–65535 is rejected during assembly. Equivalent enterprise domain configuration forms therefore do not incorrectly reject same-origin submissions.

Business and operations staff follow this sequence: locate Run from original business record → inspect pending work → inspect original final call when authorized → enter reason/ticket → query original target receipt and reconcile → inspect original Run and business outcome separately. The page uses enterprise login and does not ask users to enter or store tokens.

`READ_OPERATIONS` permits state metadata only. `INSPECT_RECOVERY_PAYLOAD` permits original payload inspection. Reconciliation additionally requires independent `RECONCILE_TOOL_RESULT`. None substitutes for original Run and current business resource access checks.

Timeline and ActiveWork opaque cursors are bound to the original Run that produced them. A cursor from one Run is rejected for another before querying the Store. Do not treat cursors as reusable cross-task page numbers or authorization credentials. On an invalid cursor format, read again from the first page of that Run, without falling back to old-format parsing.

Original business lookup selects the original adapter through trusted retained `PublishedRelease.binding()` and constructs the business operation identity from the original final call. Do not register a digest from an arbitrary request as a trusted version, or replace the original operation with the current same-named tool or a new business key.

## 6. How to resolve exceptions

| Scenario | Handling at the established entry point | Facts to preserve |
| --- | --- | --- |
| Request succeeds but HTTP response is lost | Query original status or retry the same Run / Effect / review revision reconciliation request | Missing response does not imply noncommit |
| Target returns explicit business rejection | Submit known Tool result and display business rejection from original receipt | Tool SUCCEEDED does not equal business success |
| Target receipt temporarily unreadable, unknown or conflicting | Keep unsettled; address receipt source, permission or conflict first | Do not fabricate failure or re-execute WRITE |
| Internal STEP remains UNKNOWN without original receipt | Inspect original execution and material evidence; if abandoning, use original Turn cancellation entry point | Tool result reconciliation does not replace internal STEP recovery; cancellation does not rewrite UNKNOWN as recovered or unexecuted |
| Original Run cancelled, old operation outcome arrives late | Record original result and settle original work | Original cancellation state and end time remain |
| User permission revoked during operation | Current endpoint refuses further disclosure/submission; committed facts are not rolled back | Preserve current permissions and occurred facts separately |
| Reconciliation response lost, retry rejected after login expires | Page clears sensitive content, retains initial unconfirmed request; retry same request after restoring access | Current NOT_ATTEMPTED cannot erase earlier UNKNOWN |
| Original-version implementation unavailable | Recover original artifacts and lookup adapter, then inspect original facts | No latest fallback or old material digest modification |

If the target business lacks a verifiable original-operation lookup contract, infrastructure cannot invent truth for it. The business must supply a receipt source or resolve through its existing business process; an ordinary user clicking "confirm success" cannot serve as external outcome evidence. The original CF Effect resolution admits verifiable known outcomes; original cancellation and original Longo adoption decisions remain independent.

## 6.1 Integrate receipt-bearing business writes through the unified factory

`ManagedApplicationFactory` / `ManagedApplications` support both `ReadTool` and `BusinessWrite` descriptions. The business author supplies fixed resource, exact business operation and `ManagedBusinessAdapter`. Current `execute` returns `BusinessProof`. Query and execution use the same original operation identity, but query has no power to re-execute writes. The [Managed Campaign example](../../examples/campaign-publish-consumer/MANAGED.md) demonstrates connecting existing Java business logic, formal Session HTTP, approval and original receipt reconciliation.

A trusted known result uses `BusinessReceipt` (`cfa.business-receipt/1`) to bind target resource, exact business operation, business knowledge and complete ToolResult. `APPLIED`, `NOT_APPLIED`, `UNKNOWN` and handler success are distinct; successful ToolResult does not establish that business mutation took effect. Business receipt identity excludes Run, attempt, current actor and observation time. CF retains admission and termination of the original Run / Effect.

The reference SQL implementation's `executeReceipt` performs mutation and stores the original receipt under the same transaction and resource lock owned by the target business. A hit on the original receipt for the same operation does not repeat mutation. `queryReceipt` only reads the original: absence remains UNKNOWN, absence of a typed original is UNVERIFIABLE, contradiction is OPERATION_CONFLICT. Material structure and digest validation do not prove provenance; the adapter must obtain facts through the original target's trusted query contract. The new runtime durably retains a verifiable original receipt before referencing it in the original CF result, without adding a second Effect authority.

Public approval material is `PreparedBusinessView` (`cfa.prepared-business-view/1`). Formal Java and TypeScript readers validate original Interaction, revision, target, business key, final input and material digest. Public digest of displayed material and original private prepared reference used for approval are retained separately. Reading or parsing approval material does not grant approval authority.

## 7. Adoption and publication path

Controlled verification can start with PREVIEW assembly, explicitly reporting qualification as not assessed. The formal Reviewed path uses example `ReviewedEnterpriseReadHost` and `RegisteredManagedExecutionHost.createReviewedWithOnlineReads`. Existing gates still check original runtime domain, current ACTIVE qualification, actual measured runtime, ordered artifacts, original Skill/publication and compatibility/deployment evidence. Business resource authority can be bound independently under the original online contract.

The unified factory and business-write adapter contract do not automatically grant Managed publication qualification to third-party WRITE. WRITE must still integrate through actual target approval, original business key, idempotency/query and recovery contracts. The [standalone Campaign consumer](../../examples/campaign-publish-consumer/README.md) is a bounded example of real PostgreSQL conditional publication and original receipt recovery. First-party Refund / Workspace retain their respective material contracts.

Production review should reference the same artifacts, configuration, source records and scenario results. Existing release approval, monitoring and ticket systems retain their responsibilities. Do not create a separate Agent administration console that can self-grant qualification. Determine publication qualification using [release gates](RELEASE_CRITERIA.md) and actual candidate evidence, not a second score or qualification ledger.

## 8. Maintenance cost and long-term tradeoffs

Integration cost savings mainly come from reusing existing identity, business APIs, original execution, public clients and formal operations entry points. New adapters should concentrate where business facts actually differ: fixed resources, real permissions, original versions and queryable original business receipts. A general SDK cannot safely infer them.

Keep model and business callbacks replaceable, typed contracts reusable and original facts locatable across versions. Do not elevate a particular model, framework-internal event, enterprise account store or temporary web state into execution authority. Models, frontends and enterprise platforms can then evolve separately with clear boundaries for changes requiring a new Release and requalification.

Measure the initial integration effort, then track task completion rate, mean time to resolve incidents, false rejection rate, total model cost for the same task, and tail latency in real business workloads.
