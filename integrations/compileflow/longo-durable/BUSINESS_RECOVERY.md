# Recover business operations safely

English | [简体中文](BUSINESS_RECOVERY.zh.md)

If a tool sends a refund request and the response is lost, retrying the Agent does not tell you whether the refund happened. Only the business system can establish that fact. CompileFlow identifies the Run and Effect and manages their execution and recovery. A lease or Run ID is not a business idempotency key across Runs.

The optional `business` package provides adapters for these situations. It does not add automatic recovery guarantees to existing tool bindings. Existing ordinary Agents, Durable tool bindings and local coding workflows do not need to adopt them.

## Explicitly choose a recovery contract

Choose a binding according to the guarantees of the target business system:

| Target capability | Binding | Recovery behavior |
|---|---|---|
| Repeatable read | `BusinessToolBindings.readOnly` | Repeat a read under the specified policy; results from different times need not agree |
| Permanent receipt or conditional version | `permanentReceipt` | Target commits mutation and receipt atomically; the original key returns the original result |
| Queryable operation | `queryable` | Query the original operation or handle; a 404, expired record or failed individual attempt remains UNKNOWN |
| No reliable proof | `manual` | Investigate the original result; do not automatically resend the write |
| Finite provider idempotency period | `finiteWindow` | Freeze the first deadline and forbid new dispatch after it; deduplication is not permanent |

`BusinessOperation` binds the authenticated scope, target resource, stable business key, tool name, input kind and exact raw input using a length-framed digest. It deliberately excludes Run ID. The application determines the business key and resource from trusted business rules, not model-provided authorization. JSON property-order changes alter the raw input and can cause a conflict. If the application normalizes input, it must fix that policy before admission.

`BusinessApproval` authorizes the final operation. Changing the arguments, target or key requires a new approval. Check current permission again before dispatch. This is an authorization supplied by trusted policy code, not a token that a client can construct to grant itself permission. An in-flight network request may still arrive after permission is revoked; atomic revocation requires cooperation from the target gateway.

## PostgreSQL target reference

Install the `db/longo-business/postgres` migration explicitly in the target business database, using its own Flyway history. CompileFlow and Longo's default migrations do not create these tables.

`PostgresBusinessReceipts.execute(operation, connection -> ...)` runs bounded SQL on the supplied transaction connection. The callback must not access the network or CompileFlow, or independently commit, roll back or close the connection. The business mutation and its original receipt commit together. If the commit acknowledgment is lost, query or retry using the same operation. A different intent under the same key is a conflict. Keep receipts for the entire period in which a business key can be replayed; this adapter does not expire them automatically.

For a nontransactional remote write, call `registerExternal` before initial dispatch. Only the first true result permits the initial send. Subsequent attempts query the original operation. Unresolved or conflicting operations block new mutations of the same resource; reads and unrelated resources can continue. An absent local receipt does not establish remote nonexecution.

Mutually exclusive verified final proofs are recorded separately. A conflict does not overwrite the first canonical receipt: `query` returns OPERATION_CONFLICT, while `canonicalReceipt` is for audit only. The binding validates the proof against the original operation before invoking the conflict handler. A trusted host can use `BusinessToolBindings.failRunOnConflict(store)` to request a stop through CompileFlow. A sealed Run is not reopened. The business service must resolve conflicts; the adapter does not automatically clear them or invent reversals.

A finite idempotency window uses the deadline first stored by the database. Neither restart nor a configuration change extends it. A request already sent or paused after receiving permission can arrive after the target has removed its deduplication record. For an example of a real retention-based idempotency contract, see [Stripe's idempotent requests](https://docs.stripe.com/api/idempotent_requests). Prefer permanent receipts or conditional updates when stronger guarantees are required.

### Commit durability of original evidence and target transactions

Each transaction owner must ensure durability of its own records. A later CompileFlow commit cannot flush WAL in a separate business or evidence database.

`PostgresBusinessReceipts`, owned `put`/`confirm` operations in `PostgresDurableEvidenceStore`, and `PostgresRefundAuthority` establish a local WAL durability floor before their transaction bodies. They raise an inherited `synchronous_commit=off` to `on` for that transaction only. They preserve `local`, `remote_write`, `on` and `remote_apply`, which already wait for local WAL flush. Ordinary reads do not change connection settings.

Owned evidence writes store and check original bytes in the same READ COMMITTED transaction, restoring the borrowed connection's isolation afterward. `confirmSelected` participates in the existing Managed source transaction instead of opening a new one. The refund target uses its own authorization guard, operation identity and order lock; it does not call CompileFlow or change the original UNCONFIRMED recovery protocol.

If the required transaction settings cannot be applied, do not perform the mutation or acknowledge evidence storage as successful. On lost commit acknowledgment, query the original receipt; a later rollback does not prove the previous commit failed. Database `fsync`, `full_page_writes`, standby configuration, storage and failover are deployment responsibilities.

`PostgresEvidenceCommitDurabilityTest` verifies actual PostgreSQL bytes, receipt writes, commit settings, connection restoration, configuration failure and lost postcommit acknowledgment. `TargetOnlyPostgresRefundAuthorityTest` uses verified test input to check the actual refund transaction and receipt. These tests do not establish standby visibility, failover recovery or the complete Managed approval flow.

## Public reconciliation entry after an original write occurs but its response is lost

A business receipt establishes the operation's result. Longo validates the receipt against the original tool invocation and prepares its causal result. CompileFlow uses the original Effect revision and Run state to decide whether execution can continue. These are separate decisions.

Before dispatch, Longo stores a `tool:request` index. After host restart, `host.recovery().toolInvocation(runId, effectId)` retrieves the original tool and approved input. A callback cannot supply a replacement frame, continuation, business key or instruction to execute again. If the original index, deployment or evidence is unavailable, stop rather than reconstructing it from current configuration.

The following adapter reads an original business receipt and submits it through the public recovery API. Authenticate the operator and authorize access to the original Run and resource before using it. Obtain the three business identity values from the original trusted dispatch rules and read the current `ActiveEffect` through `host.operator().listActiveWork(...)`.

```java
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolResultResolution;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRun;

final class VerifiedBusinessRecovery {
    static ProcessRun settle(
            DurableAgentHost host, PostgresBusinessReceipts business,
            RunId runId, ActiveEffect effect,
            String authenticatedScope, String originalResource, String originalBusinessKey,
            AuditPrincipal authenticatedActor, String auditContextId) {
        var original = host.recovery().toolInvocation(runId, effect.effectId());
        var operation = BusinessOperation.of(
                authenticatedScope, originalResource, originalBusinessKey, original);
        var proof = business.query(operation);
        if (!proof.operation().equals(operation)
                || proof.kind() != BusinessProof.Kind.OPERATION_RESULT) {
            throw new IllegalStateException("Original business result is not established");
        }
        return host.recovery().confirmToolResult(new ToolResultResolution(
                original, effect.effectId(), effect.reviewRevision(),
                proof.result().orElseThrow(), authenticatedActor,
                "Queried the original business receipt", auditContextId));
    }
}
```

Remote queries and manual investigation can also produce a `ToolResultResolution`, after the application authenticates and correlates the evidence. A failed HTTP attempt, missing lookup, expired deduplication key or UNKNOWN is not proof of the original result. A receipt in conflict is not an undisputed result. A confirmed tool failure is also a definite result; CompileFlow's CONFIRM_SUCCEEDED resolution acknowledges a recovered Effect result, not business success.

### Exact guarantees for retry, cancellation and revocation

- After saving the original observation, Longo rereads the Run before selecting a new result. A stopped or cancelling Run retains the observation without selecting a new result for execution.
- Source selection and cancellation are not one transaction. A concurrent stop may occur after source preparation; CompileFlow still preserves the terminal or cancellation state and does not advance or resurrect the Run. A prepared result does not establish Agent adoption.
- An identical reconciliation uses the original observation and selection. Different results cannot overwrite that observation. If a native revision conflict occurs after storing the evidence, reread the original Effect and retry with the same evidence, not another business write.
- Expiration or revoked permission for a new dispatch does not invalidate an already occurred fact. The recovery entry point never dispatches the tool; authorization for inspection and resolution must still be checked, and subsequent work follows its own current checks.
- Retain the original business receipts, deployments and evidence. In particular, `tool:request` refers to `ToolRecoveryRequest.input.frameRef`; cleanup must preserve that material. There is no automatic cleanup protocol for these facts.

`BusinessToolRecoveryConformanceTest` commits real business SQL, loses the response, reconstructs the host, disables new writes and confirms the original result through the public recovery API in compiled and interpreted execution. It also tests a cancellation and revision conflict after the observation was saved, retry with the new revision, no duplicate writes and no terminal resurrection. It exercises the low-level PREVIEW host, not Managed Release revocation or atomicity between Managed source selection and cancellation.

## Runnable enterprise examples and regressions

`EnterpriseBusinessWorkflowConformanceTest` runs refunds and campaign publication against PostgreSQL in both compiled and interpreted modes. Proposal, evaluation and execution are normal tool calls in the accepted transcript and consume the tool budget. Replaying the same operation in a second Run reads the original receipt instead of mutating business data again. If the budget is exhausted, the execute tool is not dispatched.

To run this class, set `LONGO_DURABLE_TEST_URL` to a dedicated test instance and grant CREATEDB to the test role. Each parameterized case creates and deletes its own database. Multiple Runs and recovery hosts within the case share that database.

`BusinessAdapterConformanceTest` covers concurrent business keys across Runs, conflicting intent, rollback, actual lost commit acknowledgment, unresolved-resource blocking, fixed deadlines, proof classification, final-argument approval and revocation. Without the dedicated database URL, skipped cases are not evidence of passing those scenarios.

### Standalone conditional-publication application

The [campaign publication example](../../../examples/campaign-publish-consumer/README.md) is an independent Maven application with a packaged main class, real business SQL and tests. It binds trusted scope, resource, key and final input to the original configuration and deployment identity, and uses native Wait approval. The target's revision, content digest, one publication and its receipt commit in a single transaction.

Test cross-Run business deduplication separately from reconciliation of an original Run/Effect. Run ID does not replace a business key. The verifier covers new-JVM recovery after lost commit acknowledgment, conflicting intent under the original key and temporarily unreadable original evidence. SQL failure or uncertainty is not a known business rejection.

The example uses the embedded low-level Durable PREVIEW host with `DurableAgentPublication.NONE`; it is not a Managed Session deployment. The application authenticates and authorizes approval actors. The revocation window for already dispatched requests, conflicting external evidence and deployment-specific verification requirements still apply.
