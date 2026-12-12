# Original business outcome reconciliation: integration and operations guide

English | [简体中文](DURABLE_OPERATIONS.zh.md)

An application can mount Run lookup, original tool inspection and outcome reconciliation in its existing service. Use this developer-preview API when an external operation may have completed but its result is unknown. It borrows the original `DurableAgentHost`, reads the retained invocation and queries the target receipt; it does not run another worker or maintain another recovery ledger.

Reconciliation checks what happened to the original operation. It does not accept a client-supplied success result, execute a new business write, undo a committed operation after cancellation or qualify arbitrary WRITE tools for Managed execution. Ordinary Managed READ applications and the first-party Refund/Workspace release contracts retain their own scopes; see the [capability matrix](CAPABILITY_COMPOSITION.md#5-host-configuration).

## 1. Original facts to prepare before integration

| Existing application responsibility | Integration input | What cannot substitute for it |
| --- | --- | --- |
| Original execution domain | Assembled `DomainKey` and `DurableAgentHost` | Arbitrary tenant/application/host selection from an HTTP request |
| Current identity | `ManagementRequestAuthenticator` obtains stable issuer/subject/kind and current permissions from verified credentials | Actor in the request body, browser input or mere knowledge of a Run UUID |
| Run and resource permissions | `DurableAgentOperations.AccessPolicy` checks the original Run, final Tool and business resource separately | A global administrator role or original executor credentials alone |
| Original business identity and query | `ProofResolver` returns a read-only query using the original `bindingDigest`, final invocation and business identity retained by the application | A new Tool with the same name, latest Release or newly generated business key |
| Audit sink | `AuditSink` writes to the application's existing bounded audit sink | A second recovery database that can independently decide outcomes |

The business key is retained at a trusted application entry point, independently of Run, Turn, Effect and attempt. The same business operation may be reconciled across Runs; do not automatically convert execution IDs into permanent business idempotency keys. Final arguments come from the `ToolInvocation` retained before the original dispatch, not a current form or new model-generated arguments.

For SQL WRITE in the same database, `PostgresBusinessReceipts` can commit the target mutation and original receipt on the same connection in the same transaction. For remote HTTP or cross-database operations, use the original-operation lookup/receipt contract actually offered by the target. This entry point does not promote them to a same-database transaction guarantee. The Campaign [business implementation](../../examples/campaign-publish-consumer/src/main/java/example/campaign/CampaignTarget.java) and [standalone execution guide](../../examples/campaign-publish-consumer/README.md) provide a limited runnable conditional-publish example.

## 2. Mounting in an existing service

Depend on the public `longo-service` and its paired dependencies. For the current snapshot, prepare the source assembly as described in the [Service README](../../services/longo-service/README.md); do not assume Maven Central publication. The SDK and this adapter may target Java 17 for compilation. Actual JVM gates for Managed release and specific products remain governed by the [runtime requirements](CAPABILITY_COMPOSITION.md#5-host-configuration); successful compilation does not establish qualification.

When an application is already registered through `ManagedAgentService`, call `service.operations(originalDomain, currentAccess, originalProofs, existingAudit)` during trusted startup assembly and pass the returned value to `DurableOperationsHttpHandler`. The `originalDomain` must come from the original service registry, not arbitrary HTTP request selection. This entry point borrows the original application's operator/recovery and rechecks service state before and after each Run or resource authorization. Reconciliation of existing facts remains available during drain; access is denied after closure or failure. It does not own the lifecycle of the application, database or HTTP Server.

The following is the complete application-side mounting class when the application holds the original `DurableAgentHost` directly. The caller provides its existing HTTP Server, original Host, current identity/resource policy and audit sink:

```java
package example.operations;

import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.http.ManagementRequestAuthenticator;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.operations.DurableAgentOperations;
import io.github.ohyusu.longo.service.operations.DurableOperationsHttpHandler;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpServer;
import java.net.URI;

public final class MountOperations {
    private MountOperations() {}

    public static HttpContext mount(
            HttpServer enterpriseServer,
            String mountPath,
            URI publicOrigin,
            DomainKey originalDomain,
            DurableAgentHost originalHost,
            ManagementRequestAuthenticator currentIdentity,
            DurableAgentOperations.AccessPolicy currentAccess,
            DurableAgentOperations.ProofResolver originalProofs,
            DurableAgentOperations.AuditSink existingAudit) {
        var operations = new DurableAgentOperations(
                originalDomain, originalHost, currentAccess, originalProofs, existingAudit);
        var handler = new DurableOperationsHttpHandler(
                operations, currentIdentity, mountPath, publicOrigin);
        return enterpriseServer.createContext(mountPath, handler);
    }
}
```

The application configures a bounded HTTP executor before invoking it. The gateway owns connection and header/body/response deadlines. The adapter creates no thread pool, does not start or stop the server and does not close the borrowed Host. Close workers, HTTP and other resources according to the existing service lifecycle; closing the page must not send a new business cancellation.

Use a complete path without a trailing slash for `mountPath`, for example `/agent-operations`. The path is at most 256 characters; each segment uses ASCII letters, digits, underscores or hyphens. Use the externally visible HTTP(S) origin for `publicOrigin`, for example `https://operations.example.com`, with no path (including a trailing slash), query, fragment or user credentials. Explicit ports must be in 1–65,535. Configuration normalizes host case and omits the default HTTP/HTTPS port. Preserve the original path and same-origin relationship; avoid reverse-proxy rewrites that send requests into another domain.

The page is at `/agent-operations/`. The browser uses only the existing enterprise login session. After verifying the session, the gateway supplies verified Bearer credentials to backend requests. The gateway must isolate direct access and overwrite corresponding authentication headers from clients. The page neither receives nor stores tokens and never asks users to enter them. Direct API clients may supply Bearer credentials through the application's existing management authentication. Do not record actual credentials in URLs, source repositories, diagnostic logs or example results.

The adapter supplies no-store, embedding prevention and a restricted CSP, and does not enable cross-origin requests. Gateway authentication, TLS, connections and resource protection remain deployment responsibilities. The example's loopback identity fixture is not an SSO implementation.

### 2.1 Reusing an assembled Managed service

With an existing `ManagedAgentService`, use `service.operations(trustedDomain, currentAccess, originalProofs, existingAudit)` to obtain the reconciliation entry point for the original domain, then mount `DurableOperationsHttpHandler` as above. It borrows the operator/recovery of the existing application in that domain and rechecks service lifecycle. The application need not retrieve an internal Host itself, and no additional executor is created. The borrowed entry point denies calls after service closure.

The `trustedDomain` must come from trusted assembly. The original query implementation recognizes only the application's previously retained `PublishedRelease.binding()` and corresponding original adapter. Do not dynamically create trusted mappings from unknown digests returned by inspection. See the [enterprise integration guide](ENTERPRISE_ADOPTION.md) for assembly examples and responsibilities of existing enterprise systems. The default `ManagedServiceMain` does not automatically expose this route; the application must explicitly choose its existing enterprise login, gateway and resource authorization entry points.

### 2.2 Preserving operations access during drain and overload

In the existing enterprise gateway and bounded HTTP executor, the deployer should reserve finite concurrency, queue and response budgets for the reconciliation page, static assets and all APIs in section 4. Configure them together using the exact `mountPath` and complete route table, so that after loading the page, an operator can still query, inspect and reconcile original items. The independently mounted `DurableOperationsHttpHandler` does not own an executor. The first-party `SessionHttpServer` request-pool partition does not automatically cover it; reuse the enterprise's existing management traffic capacity policy and verify actual allocation.

`ManagedAgentService.readiness().ready()` is true only in `RUNNING` when all original applications are healthy. When admission of new business stops, the gateway should evaluate the existing-fact operations entry point separately: the backend still permits reconciliation with current permissions in `DRAINING` / `DRAINED`, and denies access in `CLOSED` / `FAILED`. A retained operations route must still enforce original authentication, resource authorization, connection and request limits. Gateway configuration must not treat every `ready=false` state as eligible for reconciliation.

Deployment verification should cover the following actual scenarios. These are tests the integrator must perform, not claims that this document has verified enterprise gateways, SSO or database capacity:

| Scenario | Required observation |
| --- | --- |
| Ordinary business capacity is exhausted | An authenticated operator can still load the reconciliation page, read the original Run, inspect the original Tool and reconcile its outcome through the same formal entry point; operations capacity itself remains bounded |
| Service enters `DRAINING` / `DRAINED` | New business is rejected; original-fact reconciliation is reachable with current permissions; after closure or failure, backend denial is respected |
| Control or reconciliation response is lost, then permission expires | Uncertainty of the original request is preserved; the recovery entry point does not bypass authentication; after permission is restored, observe original state or explicitly retry the same original request |

## 3. Implementing the original business receipt query

`ProofResolver.resolve(domain, original)` receives the original domain and a `ToolInspection` containing the original deployment binding digest and final invocation. Implement it in this order:

1. Locate the original business scope, resource key, business key and target lookup contract using trusted original application records.
2. Verify that the query implementation belongs to `original.bindingDigest()`. If the original version is unavailable, return unavailable rather than falling back to a new version with the same name.
3. Construct `BusinessOperation.of(scope, resourceKey, businessKey, original.invocation())` using the original final invocation.
4. Return a `BoundProofQuery` whose query only looks up an existing receipt for that original operation on the target. Bound actual I/O according to the adapter contract. Do not dispatch, retry or cancel the business operation. Retaining original Longo evidence after querying and writing to the target business again are distinct steps; the next subsection defines the formal Managed query boundary.

`DurableAgentOperations` rechecks the binding digest, the operation's final-invocation binding and the operation identity of the returned proof. It cannot establish receipt authenticity on the application's behalf: the target adapter must verify the response source, original key, resource, final intent and result. Constructing `BusinessProof.result(...)` is not itself authentication.

`UNKNOWN`, `UNVERIFIABLE`, `OPERATION_CONFLICT` and all other non-`OPERATION_RESULT` classifications do not submit a result. No receipt found, query exception, timeout or missing proof cannot establish that the operation was not executed. Even a proof that the entire operation was not executed does not authorize redispatch through this entry point; a new business action must follow its own current admission, approval and authorization contract.

See [CampaignOperations](../../examples/campaign-publish-consumer/src/main/java/example/campaign/CampaignOperations.java) for an existing runnable assembly. It composes the interface using original configuration, binding, invocation and target receipt. Its loopback authentication, switchable proof and fault controls are acceptance fixtures, not production identity services.

### 3.1 Using the original query implementation of a registered Managed business

When the original application has assembled its business Host through `ManagedApplications.businessAssembly(...)`, obtain the proof resolver directly from that original assembly:

```java
import io.github.ohyusu.longo.service.application.ManagedApplications;
import java.time.Duration;

var originalProofs = ManagedApplications.businessProofs(
        originalAssembly, Duration.ofSeconds(10));
var operations = service.operations(
        trustedDomain, currentAccess, originalProofs, existingAudit);
```

Both `originalAssembly` and `trustedDomain` come from trusted startup registration; the application still supplies `currentAccess` and `existingAudit`. The factory queries using the original deployment, adapter, approved preparation and final invocation. It neither creates mappings from HTTP requests nor falls back to the latest version. [ManagedCampaignConsumer](../../examples/campaign-publish-consumer/src/main/java/example/campaign/ManagedCampaignConsumer.java) uses this assembly path; this and the custom resolver above are two existing integration options.

"Read-only" here means not dispatching or modifying target business operations. After receiving a verified permanent typed receipt, the formal query implementation first retains the original receipt and its canonical Tool result as immutable Longo material, then returns a proof with references. Retention does not mean that the result has been confirmed, adopted by the Agent or authorized for a new dispatch. `DurableAgentOperations` continues to recheck current management and resource permissions after the query returns; later revocation, audit failure or response loss cannot roll back original facts already retained. See [ManagedApplications](../../services/longo-service/src/main/java/io/github/ohyusu/longo/service/application/ManagedApplications.java) and [PostgresManagedBusinessRuntime](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresManagedBusinessRuntime.java) for implementation.

The supplied `Duration` must be positive and at most one minute. It specifies the target query deadline, starting when the returned query actually runs. This synchronous bridge does not interrupt the adapter thread or impose a hard total deadline on the entire HTTP call. Each stage needs its own actual I/O bounds:

| Stage | Deadline responsibility |
| --- | --- |
| Locate the original deployment, preparation and approval material | Happens before the target query starts; observes original data source connection acquisition and SQL deadlines |
| Query the permanent target receipt | The trusted adapter receives the deadline for this target query; adapter and Host own bounded connection acquisition, network and statement waits |
| Retain original Longo receipt material | Outside the target query's `Duration`; observes its own data source deadlines |
| HTTP request and body delivery | Gateway, service executor and page have their own observation budgets; see the page's 30-second budget in section 5 |

Consequently, the example's `Duration.ofSeconds(10)` does not mean "at most ten seconds from HTTP request start to response delivery." JDBC `setQueryTimeout` bounds statement execution, and pgJDBC connection, read and cancellation signal timeouts apply to different I/O. They do not automatically compose into an end-to-end business deadline. Integrators must configure and verify each stage against the actual adapter. An already performed original operation or retained proof does not become "not executed" because observation timed out. See [Java 21 Statement](https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Statement.html) and [pgJDBC connection parameters](https://jdbc.postgresql.org/documentation/use/).

## 4. Authorization and protocol

| Entry point | Current permission and effect |
| --- | --- |
| Page and static assets | `READ_OPERATIONS`; authentication is also required for the page itself |
| Run state, ActiveWork, Timeline | `READ_OPERATIONS` plus original Run permission; no Tool input/result payload |
| Original Tool inspection | `INSPECT_RECOVERY_PAYLOAD` plus original Run and resource permissions |
| Original Tool reconciliation | `RECONCILE_TOOL_RESULT` and independent `INSPECT_RECOVERY_PAYLOAD`, plus original Run and resource permissions |

Credentials are reauthenticated on every operation. After long I/O, before returning payload and at result submission, the original stable identity and current permissions are checked again. Credential rotation may retain the same stable actor; credentials that map to a different actor cannot borrow original request permissions. The external identity service and business submission are not in one transaction: revocation or response loss after submission does not undo committed facts.

Protocol relative to `mountPath`:

| Method and path | Request content |
| --- | --- |
| `GET /v1/runs/{runId}` | No body; read original Run |
| `POST /v1/runs/{runId}/work` | `{}` or original cursor / limit; read a bounded ActiveWork page |
| `POST /v1/runs/{runId}/timeline` | `{}` or original cursor / limit; read a fixed-snapshot Timeline page |
| `GET /v1/runs/{runId}/tools/{effectRef}/inspection` | No body; read original final Tool and binding |
| `POST /v1/runs/{runId}/tools/{effectRef}/reconcile` | Original review revision, handling reason and optional audit correlation |

The `effectRef` is a URL-safe reference supplied by the ActiveWork response. Direct clients may also encode the original effectId UTF-8 bytes as unpadded Base64URL; the service decodes and validates canonical original Effect identity. Do not substitute a Tool name, Run ID or mutable sequence number.

All POST requests require a single `Content-Type: application/json` (optionally `charset=utf-8`) and a single `X-CFA-Operations: 1`. When supplied, `Origin` must exactly match the normalized public origin; `Sec-Fetch-Site` must be `same-origin` or `none`. Requests with `Content-Encoding` are rejected. Counts, revision, sequence and limit use canonical decimal strings to avoid JavaScript number rounding. Request limit is 16,384 bytes, response limit 4 MiB; the default page size is 50 and maximum is 200. Unknown fields, duplicate JSON fields, noncanonical numbers, path encoding and paths with a query are rejected.

Reconciliation request example:

```json
{
  "expectedReviewRevision": "9",
  "reason": "核实原发布操作的目标回执",
  "auditContextId": "incident-27"
}
```

reason is required bounded text without control characters; auditContextId is an optional bounded correlation identifier. The body does not accept actor, result, proof, business key, binding override or continuation. The service obtains the audit actor from the authenticated context, the business outcome from the original query implementation, and generates and decides continuation through the existing Longo/CF path.

## 5. Operating procedure and interpreting results

1. Obtain the original Run ID from the business correlation record and find the Run on the page.
2. Read pending items. Enter receipt reconciliation only when there is an actual original Tool item awaiting reconciliation. State-view permission does not grant payload-read permission.
3. If needed, inspect the original invocation to check final arguments and original deployment binding, then enter a handling reason and audit correlation.
4. After submitting reconciliation, the service queries the original target receipt. A known result enters original Longo observation and CF Effect resolution; no new target write starts.
5. Interpret the response, original Run and business receipt separately; do not treat any single state as total success.

| Observation | Meaning and next step |
| --- | --- |
| `resultSubmitted=false` | Target proof is insufficient or conflicting; original fact is still unresolved. Restore the original receipt source/material/permission first |
| `resultSubmitted=true` | Original result submission returned; does not mean Agent adopted it or that business necessarily succeeded |
| `toolOutcome=SUCCEEDED` | Tool contract returned a known result; it may still be business `REJECTED` and must be interpreted under the original domain contract |
| Original Run is `CANCELLED` | Cancellation is preserved; reconciling a late original result does not reopen the Run |
| HTTP `reconciliationOutcome=UNKNOWN` or connection loss | Cannot establish that no submission occurred; observe original state or retry the same original Effect/review revision and reconciliation request |
| HTTP `reconciliationOutcome=NOT_ATTEMPTED` | This call has not entered reconciliation; does not mean the original business operation never happened |
| HTTP success body with missing fields, invalid types/combinations, another Run, or failure body violating error protocol | This response cannot confirm reconciliation; page retains `UNKNOWN` and the same original request |

Repeated lookup/response recovery after submission does not require the original Effect to remain in ActiveWork. Completed items may disappear from that page; this does not justify changing the key or executing the business WRITE again. Retain the occurrence, review revision, reason and audit correlation of the original reconciliation request. If the original revision conflicts, first inspect current original facts, then let an authorized operator decide what to do; do not blindly replace the revision to overwrite a conflict.

Before updating reconciliation state, the page validates boolean `resultSubmitted`, `proofKind`, `toolOutcome`, the original request's Run ID, valid Run state and the combination of those fields in a successful body. Neither HTTP 200 nor parseable JSON alone establishes confirmation; an empty object or string `"false"`, for example, is not a valid result. A failure response must also satisfy the error protocol before this call can be accepted as `NOT_ATTEMPTED`; the presence of that string alone cannot remove uncertainty. 401/403 still clear disclosed payload according to HTTP status.

The page waits a total of 30 seconds from issuing the request to reading the full response body. If a same-origin reconciliation request loses its connection before receiving response headers, the page resends the same original request to the same address once within the remaining time, retaining its body and audit correlation. Further disconnection, redirect, response-body read failure or observation timeout causes the page to retain the original request and `UNKNOWN`. The operator may inspect current state or explicitly retry the same reconciliation request. An observation timeout does not cancel the business operation and cannot prove `NOT_ATTEMPTED`.

While open, the page retains the same retry command and marks its original Run and Effect in a separate handling record; viewing other Runs does not overwrite an unconfirmed request. After a first response loss, a subsequent retry's NOT_ATTEMPTED or temporarily unreadable proof cannot remove prior UNKNOWN. Only confirmation of the original result submission clears that uncertainty. 401/403 clear disclosed payload while retaining the unconfirmed original request for handling after permission restoration. The page is not a durable recovery authority; after closing/reloading, locate the item again using the business correlation record and original Run. Session cancellation and fact reconciliation here are different operations; this entry point adds no pause/resume/cancel commands.

## 6. Adoption and verification boundaries

The mounting class needs the original Host, current identity, resource authorization, historical read-only receipt query and existing audit sink. Measure integration time and operational handling in the actual application rather than treating a controlled example as evidence of lower adoption cost.

Long-term regression coverage:

- [DurableAgentOperationsTest](../../services/longo-service/src/test/java/io/github/ohyusu/longo/service/operations/DurableAgentOperationsTest.java): original identity, authorization, original version, outcome classification and submission boundary.
- [DurableOperationsHttpHandlerTest](../../services/longo-service/src/test/java/io/github/ohyusu/longo/service/operations/DurableOperationsHttpHandlerTest.java): real loopback HTTP authentication/authorization, original-command retry, response loss and late revocation; native/proof are controlled recording collaborators, not a real database.
- [Operations page response regression](../../scripts/operations-response.test.mjs): Node built-in tests directly load the production page script and HTML, driving events with a minimal DOM and fetch substitutes. Covers malformed bodies, retention of original requests and valid responses; verifies the page's knowledge state, not actual browser, gateway or database acceptance. Existing CI Node jobs include this gate; it can also run from the repository root as `node --test scripts/operations-response.test.mjs`.
- [Campaign standalone consumer](../../examples/campaign-publish-consumer/README.md): real PostgreSQL target and original receipt; exact success denominator, modes, artifacts and limitations follow the corresponding original execution records.

On an explicit Maven repository prepared with paired CF artifacts, run the existing Service test module:

```bash
./mvnw -B -ntp -Pcompileflow-durable -pl :longo-service -am \
  -Dmaven.repo.local="$LONGO_M2" \
  -Dtest=DurableAgentOperationsTest,DurableOperationsHttpHandlerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

First set `LONGO_M2` to the actually prepared repository; this command does not substitute for checking original artifact/source consistency. Targeted HTTP contract regression, actual business SQL recovery, enterprise gateway/SSO deployment and formal qualification are separate verification scopes. Current release and production status still follow the project's original qualification ledger.
