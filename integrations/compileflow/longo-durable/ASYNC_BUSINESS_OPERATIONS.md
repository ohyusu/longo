# Asynchronous business operations and Durable tools

English | [简体中文](ASYNC_BUSINESS_OPERATIONS.zh.md)

## Execution boundary

A normal Durable tool call returns a single terminal `ToolResult` through `DurableToolExecutor.execute(ToolInvocation, DurableEffectContext)`. The binding's manual, retry and reconcile policies determine what happens after an execution failure. Reconciliation is not a polling loop for a business job that is still running normally.

Decide what the tool promises to finish. If `enqueue_job` promises only durable acceptance, returning an accepted job reference is a successful tool result. If the tool promises the final job result, acceptance alone is not success. For long waits, build an explicit business process with Effect, Wait and Effect rather than holding the tool thread.

The bundled Agent flows already support specific waits. `DurableAgentContinuation.Route` contains STEP, PROVIDER, ADMISSION, APPROVAL, QUESTION, TOOL, FINALIZATION and DONE. An interaction is valid only in APPROVAL or QUESTION. The frame has an explicit schema version, and preparation fixes the original Plain or Managed process definition and deployment identity. Managed Child collection also has its own prepare/wait/accept path within the foreground tool occurrence. The registered Session's RESPOND capability currently supports tool approval, not questions; deployment rejects a question binding for that Session. There is no public general-purpose contract that automatically suspends the Agent flow when an arbitrary tool returns pending.

Avoid these alternatives:

- Returning UNKNOWN for normal pending work, then polling it through a failure reconciler.
- Returning success text before the promised result is available and relying on the model to decide when to poll.
- Sleeping or waiting indefinitely for a future inside an Effect.
- Maintaining a second execution queue, lease or retry mechanism, or editing internal frame state to bypass the process.

The [CI example](../../../testing/conformance/longo-durable-conformance/CI_JOB_EXAMPLE.md) is a limited exception. It maps `RUNNING` to `UNKNOWN` for an unconfirmed final result because the service can look up and cancel the same job by its original operation key. It follows the original stop intent and hands off to manual review when its reconciliation budget expires. Prefer an explicit Wait for long jobs that support callbacks.

## Standalone business Run example

The [standalone asynchronous operation example](../../../examples/durable-async-operation-standalone/README.md) uses public CompileFlow artifacts. It shows how to submit an asynchronous business request and resume the original Run without holding a worker while waiting:

1. **Prepare Effect:** check the original Run and Effect, save the immutable request and derive its `operationId`. Do not execute the long operation here.
2. **Wait:** register the original absolute deadline and a receipt-digest output. CompileFlow commits the Wait and its notification atomically.
3. **Outbox:** a trusted receiver processes `WAIT_COMMITTED`. First acceptance checks the original deadline and current business permission. Repeated delivery must not dispatch another operation.
4. **Callback:** save the immutable business receipt, then call `completeWait` with the expected Run ID and the original Wait capability recovered from protected storage. An identical callback can be repeated; conflicting identity or result is rejected.
5. **Adopt Effect:** use the committed `WaitOutcome` to decide whether to adopt the original receipt. Restart does not create another request or renew its deadline. A late receipt remains a business fact but cannot reverse TIMED_OUT.

There are three distinct facts: the business operation's receipt, the Wait decision, and adoption of the result by the process. The callback's receipt write and `completeWait` are separate transactions.

If the Wait has not completed and the database time sampled after acquiring the Run/Wait lock has reached the deadline, a stored receipt does not turn expiration into completion. If the Wait already completed in time, the same canonical completion payload can be replayed after the deadline while the original records remain retained. Conflicting payloads still fail; whether execution continues depends on the original Run. `resolvedAt` records the authoritative time after acquiring the lock, not the time JDBC commit returned. The Run state returned by `completeWait` does not establish that adoption has happened.

Retry an unconfirmed completion using the original operation, receipt and Wait capability. A saved receipt by itself is not a reliable delivery queue. Do not create a new Run or issue another business request to retry the callback.

The example uses immutable Request, Prepared, Receipt and Outcome records. Their digest encoding is length-framed strict UTF-8; invalid Unicode is rejected, as is NUL in PostgreSQL business text. `implementationDigest` is a fixed declaration in the example; a deployment must bind it to actual application artifacts. The example's operation ID identifies one Run and prepare Effect. For deduplication across Runs (for example, a refund or invoice), use a separate stable business key. CompileFlow owns execution, Outbox delivery and timeout; the business ledger records application facts.

## Acceptance and evidence boundaries

Run the standalone example's verifier against a dedicated PostgreSQL database. `verify.py` uses twelve independent JVMs, testing normal execution, concurrent preparation in one Run, Wait and Outbox recovery, duplicate/conflicting/wrong-identity callbacks, historical timely completion, expiration and rejection of already-expired dispatches.

The four prepare/adopt crash cases each test one of two points:

| Crash point | Required recovery |
|---|---|
| Business ledger committed, before Action returned | Native lease reclamation produces UNKNOWN; the original RETRY plan schedules attempt 2 of the same Effect |
| Store `recordEffectResult` returned ACCEPTED, before the worker received acknowledgment | Read the committed result, keep attempt 1 and do not reenter the Action |

Both verify the original Run, complete Prepared/Outcome digests, original input, deadline, unique Wait and one business acceptance. Instrumentation records entry and commit inside actual `EffectInvocation.current()`; the Store proxy delegates the real write before injecting failure. The parent verifies the process PID and `Runtime.halt` exit code. The verifier does not modify CompileFlow tables or classify uncertainty as nonexecution. It retains native attempts, results and journal facts separately from direct ledger replay.

`wait_before_restart` is sampled before the recovery JVM starts workers, not immediately before the old process exits. It distinguishes an already existing Wait from one not yet created. Recovery always uses the original Prepared request.

`verify-callback-ack.py` separately tests lost callback acknowledgment in three JVMs per case: prepare, inject the response failure and close normally, then recover. The original deadline passes in both cases. A saved receipt without a completed Wait leads to native timeout; a timely completed Wait retains its decision and the process adopts the original result. Record these results separately from the 53 cases in `verify.py`.

These are controlled business-ledger tests, not calls to real payment, publication or SaaS APIs. The crash tests cover process death and acknowledgment loss at the specified points, not database failover, disk corruption or general third-party network behavior. The callback tests inject a controlled response error, not a process kill or lost JDBC commit response. Read the generated `summary.json` for the outcome of the actual run.
