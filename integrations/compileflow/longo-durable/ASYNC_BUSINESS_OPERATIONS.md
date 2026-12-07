# Ordinary asynchronous business operations and Durable Tool boundary

English | [简体中文](ASYNC_BUSINESS_OPERATIONS.zh.md)

## Execution boundary

Current `DurableToolExecutor.execute(ToolInvocation, DurableEffectContext)` returns one authoritative `ToolResult`. `DurableToolBinding` manual, retry and reconcile describe recovery policy after Effect failure. Reconcile is not a status polling loop for ordinary business pending state.

Fixed destinations of `DurableAgentContinuation.Route` are STEP, PROVIDER, ADMISSION, APPROVAL, QUESTION, TOOL, FINALIZATION and DONE. Interaction field is valid only for APPROVAL / QUESTION. `DurableAgentFrame` uses explicit schemaVersion; exact Plain / Managed graph source and deployment identity freeze with prepared input. Managed Child collect can compose prepare / Wait / accept on the same foreground Tool occurrence. Ordinary Host / legacy Inbox Approval / Question have separate dedicated Waits. Registered Session supporting RESPOND currently supports only toolApproval interaction; question binding is rejected during deployment. Shared wait-description recognition of Question does not establish that Session exposes Question command. What is missing is a **unified public contract** for suspending original Agent graph automatically after an arbitrary ordinary Tool returns pending, not a requirement that all async work create a separate Run.

If success boundary of `enqueue_job` explicitly means durable acceptance only, returning accepted jobRef can be legal SUCCEEDED. Do not disguise business pending that has not met Tool's success contract as completion.

Do not fake general async capabilities by:

- returning UNKNOWN from synchronous executor and polling normal business progress through reconciliation;
- encoding business pending in success text and having model guess when to query again;
- waiting indefinitely for Future or sleeping/polling inside synchronous Effect;
- creating equivalent Run / lease / retry queues or mutating existing Frame private fields to bypass flow.

## Standalone business Run example

Standalone consumer: [durable-async-operation-standalone](../../../examples/durable-async-operation-standalone/README.md).

It consumes public CF artifacts directly and composes one application business graph:

1. **prepare Effect**: validate actual original Run / Effect, durably freeze Request and derive operationId. Store business request only; do not execute long operation.
2. **Native Wait**: register frozen absolute deadline and receiptDigest output. CF atomically commits Wait and notification.
3. **Native Outbox**: only trusted receiver receiving WAIT_COMMITTED may accept original business operation. First acceptance rechecks business permission and original deadline; duplicate event does not redispatch.
4. **Exact business callback**: record immutable original receipt, then complete native Wait with expectedRunId and original encrypted Wait capability. Same callback is replayable; mismatched identity or opposite result rejects.
5. **adopt Effect**: read and adopt exact original receipt according to committed WaitOutcome. Restart creates no new request, renews no deadline and reexecutes no business operation. Late receipt remains external fact without reversing TIMED_OUT.

Business receipt, native Wait decision and final adoption are three separate facts. Callback commits business receipt before calling `completeWait`; the two steps are not one transaction. If native Wait has no completed decision and authoritative time read after acquiring Run/Wait lock reaches original deadline, a stored receipt does not change native timeout into completion. If native Wait was adjudicated COMPLETED according to native authoritative time, identical canonical payload may replay after deadline while original Run/Wait facts remain. Conflicting payload still rejects; whether execution continues depends on original Run state. `resolvedAt` is database authoritative time read after acquiring lock, not JDBC commit completion time. Run state returned by `completeWait` does not mean business result has been adopted.

Integrator must retry unconfirmed completion request with original operation, receipt and Wait capability. Business receipt may be separately retained for audit but is not itself a new reliable delivery queue. Do not claim native Wait completed just because receipt stored, or create new Run/redispatch business for retry.

Request / Prepared / Receipt / Outcome use strongly typed immutable records. Digests use strict UTF-8 and length-prefixed encoding, rejecting invalid Unicode; business text entering PostgreSQL also rejects NUL. `implementationDigest` is a frozen application declaration here; production host must bind it to accurate deployment artifacts, and example does not automatically prove JAR content. Example operationId binds original Run / prepare Effect, with idempotency scope of original occurrence. Deduplication of business refunds, invoices and other operations across new Runs must be defined by separate business intent key. CF owns all execution, Outbox delivery and timeout; example business ledger retains application facts only. It adds neither generic runtime nor application scheduler.

## Acceptance and evidence boundaries

`verify.py` uses twelve independent JVMs and one dedicated PostgreSQL database. Reports cover basic behavior, same-Run concurrent preparation and native Effect crash recovery. Target acceptance covers native Wait, Outbox redelivery after lost ACK following acceptance, original Run recovery, duplicate/conflicting/wrong-identity callbacks, late recovery after historical timely completion, no late-result adoption after timeout and no dispatch of expired request.

Four fault/recovery JVM pairs cover two distinct windows each for prepare and adopt: business ledger committed while Action has not returned; actual Store `recordEffectResult` returned ACCEPTED but worker has not received ACK. First must produce UNKNOWN through native lease reclamation, and frozen RETRY policy schedules attempt 2 of **the same Effect**. Second must read original canonical result, retain attempt 1 and not reenter corresponding Action. Both verify original Run, complete Prepared/Outcome digests, original input envelope, business deadline, unique Wait and one business acceptance.

Observer records entry/commit only within actual `EffectInvocation.current()` scope. Store proxy delegates actual call first and never fabricates receipt. Parent process verifies specified `Runtime.halt` exit code and PID. CF owns lease, UNKNOWN, RETRY and continuation; tests do not write CF tables or declare uncertain outcomes NOT_EXECUTED. Database original attempt/canonical result and Journal facts remain in result; direct ledger replay results recorded separately.

All four windows are exact: they verify process death and interruption before ACK reaches caller, not database primary/standby failover, disk corruption or arbitrary real third-party network semantics. Report field `wait_before_restart` is sampled **before recovery JVM starts CF workers** to distinguish existing Wait from not yet first-created Wait, not an instantaneous pre-exit snapshot. Recovery always uses original Prepared.

`verify-callback-ack.py` separately verifies callback acknowledgment boundary. Each scenario uses three independent JVMs, setup, fault and recover: actually prepare and close workers, inject dedicated response exception at callback boundary, release resources normally and exit, then recover in new JVM. Both scenarios cross frozen original deadline: committed receipt without completed Wait follows native timeout; timely completed Wait retains original decision and adopts original result. This verifies controlled response failure and cross-JVM recovery, not forced process death, real network loss or lost JDBC commit response. Record actual results of this gate separately from the 53 cases of `verify.py`.

Acceptance uses locally controlled business ledger to simulate external service durably accepting operationId, not actual third-party SaaS, payment or publication APIs. Results cannot promote the entire real external-write response-loss matrix to complete. Read actual generated summary.json to determine run success; source existence or compilation does not substitute for execution evidence.
