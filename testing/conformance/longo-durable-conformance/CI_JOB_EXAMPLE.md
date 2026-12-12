# CI job Tool: reuse the original Effect until the final result

English | [简体中文](CI_JOB_EXAMPLE.zh.md)

The Tool contract of this reference implementation is "run CI for a specified source revision and return the final result." CI accepting the submission establishes only that a job has started; it cannot be submitted to the model prematurely as Tool success. The implementation uses the existing `DurableToolBinding.reconcile`; production Core and CF need no new state or interface.

Reference code:

- [CiJobToolExample.java](src/test/java/io/github/ohyusu/longo/durable/conformance/CiJobToolExample.java): binding, original job lookup and cancellation.
- [CiJobToolConformanceTest.java](src/test/java/io/github/ohyusu/longo/durable/conformance/CiJobToolConformanceTest.java): real Longo Host, CF Worker, PostgreSQL and a reopenable local CI job file.

## What the author supplies

The author implements a business-specific `CiService` for submission, lookup by original identity, cancellation of the original job and durable recording of verified CI callbacks. Assemble the binding once:

```java
var binding = CiJobToolExample.bind(
        resolvedTool,
        implementationDigest,
        EffectRecoveryPlan.reconcile(
                1, 720, Duration.ofSeconds(5), Duration.ofHours(1)),
        ciClient,
        nativeEngine::getRun);
```

`Harness` demonstrates the assembly order when constructing the Host before obtaining `nativeEngine`. The supplied read function must query the original CF Run, not a separately created business cancellation flag. The test uses `completesRun()` so the final CI result completes this Agent request directly; ordinary tools can continue the Agent loop after confirmation.

The wrapper centralizes the execute/reconcile result mapping and cancellation checks that each author would otherwise have to repeat. It remains copyable business reference code, not a general-purpose suspending Tool API.

This example uses bounded reconciliation for `RUNNING` jobs because the original operation key supports both lookup and cancellation. An unconfirmed final result is `UNKNOWN`. Exhausting the budget requires manual review. For long jobs with callbacks, prefer an [explicit Wait](../../../integrations/compileflow/longo-durable/ASYNC_BUSINESS_OPERATIONS.md).

## Facts and lifecycle

| Fact | Authority and handling |
| --- | --- |
| Original job identity | `DurableEffectContext.idempotencyKey()`, the same CF Effect ID. Submission, lookup, cancellation and callback all bind this identity and original input. |
| CI has accepted or is still running | CI job fact is known but the final Tool result is unconfirmed. execute returns `UNKNOWN`; the bridge enters the original Effect's frozen RECONCILE policy without submitting a final failure to the model. |
| Callback precedes execute return | The CI service persists the terminal state before acknowledging the callback. The next reconciliation reads that fact, without depending on a WaitToken not yet created or an in-memory callback table. |
| Submission response lost | Reconciliation queries by original Effect ID. Not found remains unknown; the example neither resubmits nor treats "not found" as "definitely not executed." |
| Host reopened | New Host and CI client read the same CF, Agent evidence and external job facts, continuing the original Effect. |
| Cancellation | Read CF's first durable stop intent and use that same stop intent to request cancellation of the original job. When status lookup is unavailable, an independently available cancellation endpoint may still be invoked. No cancellation without the original stop intent. Request success is not job cancellation confirmation. |
| Late success after cancellation | Preserve the actual successful job result and settle the original Effect. Original Run cancellation remains unchanged; Agent execution does not resume. |
| No terminal state for a long period | Exhaustion of reconciliation attempts or recovery deadline enters the existing manual review flow. Authors must set a finite budget for the CI duration; this is not infinite waiting. |

The default `WAIT_CONFIRMED` stop policy retains the unresolved Effect until the original job outcome is confirmed. The example does not complete a "submit job" Effect and then attach a bare Wait, so cancellation does not lose the identity of an externally running job.

External CI must support a stable client operation key and lookup by that key, or an equivalent durable association must already exist in business integration. Returning only a random job ID that cannot be looked up from the original key is insufficient for recovery after response loss. The client must also bind response identity, reject input conflicts and use the I/O deadline supplied for each call.

## Offline execution verification

The test connects neither to a model service nor real remote CI. It requires real local PostgreSQL and built paired CF dependencies. "Offline" means controlled business dependencies, not omitting the database.

Run the following commands from the Longo root with JDK 21 or later. `CF_SOURCE` must point to the paired CompileFlow checkout at the commit recorded by [upstream.ref](../../../integrations/compileflow/upstream.ref), not an arbitrary SNAPSHOT. See the [paired dependency guide](../../../integrations/compileflow/README.md). Each project uses its own Maven wrapper. `LONGO_DURABLE_TEST_URL` must point to explicitly isolated test PostgreSQL, with a test role having `CREATEDB`. Each case creates a random database and preserves it for failure diagnosis; no other database is cleaned.

```bash
set -eu
export TEST_M2="$PWD/target/ci-job-example-maven-cache"
export CF_SOURCE="$PWD/../compileflow"
export CF_REV="$(cat integrations/compileflow/upstream.ref)"
mkdir -p "$TEST_M2"

(
  set -eu
  cd "$CF_SOURCE"
  test "$(git rev-parse HEAD)" = "$CF_REV"
  ./mvnw -B -ntp -Dmaven.repo.local="$TEST_M2" \
    -pl compileflow-durable/compileflow-durable-postgresql,compileflow-durable/compileflow-durable-runtime,compileflow-tbbpm \
    -am -DskipTests install
)

export LONGO_DURABLE_TEST_URL='jdbc:postgresql://127.0.0.1:15432/cfa_ci_fixture'
export LONGO_DURABLE_TEST_USER='cfa_ci_fixture'

./mvnw -B -ntp -Dmaven.repo.local="$TEST_M2" \
  -Pcompileflow-durable,compileflow-integration,compileflow-durable-conformance \
  -pl testing/conformance/longo-durable-conformance -am \
  -Dtest=CiJobToolConformanceTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

A fresh Maven cache first needs build dependencies downloaded. Once prepared, both Maven invocations above may use `-o`. Set `LONGO_DURABLE_TEST_PASSWORD` according to the existing test domain's configuration. Without the test URL, JUnit skips this class; a skip is not successful verification.

Four scenarios run in both COMPILED and INTERPRETED modes:

1. Callback precedes submission response; repeating the same callback is idempotent and conflicting results are rejected; the same Effect remains.
2. CI durably accepts submission but the response is lost; close the Host, reopen the CI client, record a callback while the Host is down, then reopen Host to complete the original task.
3. Cancellation request is recorded but its result remains unconfirmed, so the Run is not terminal yet. After reopening, accept late success of the original job; Effect settles and Run remains cancelled.
4. Persistent status lookup failure initially preserves UNKNOWN and failure diagnosis. After receiving the original CF stop intent, use an independently available cancellation endpoint to confirm original job cancellation, preserving the same Effect, operation key, input and stop intent. Submission still occurs only once.

Assertions read native `cf_durable_effect` to check the single Effect, `dispatch_attempts=1`, actual reconciliation count, no manual review while unresolved and final settlement. Business files independently establish that actual submission calls and job counts are both 1. The test prints `CI_EXAMPLE` lines recording original Run/Effect identities and actual counts for each scenario.

## Explicit boundaries

The local CI stub stores one job through atomic file replacement; tests use only one client instance at a time. They verify reopening the client and Host, not multi-process concurrency, power-loss recovery or real CI integration authentication. Callbacks are injected through controlled methods. No HTTP Webhook server, signature verification or cross-tenant authorization is provided.

Callbacks do not wake CF directly. Lookup follows the frozen `recoveryDelay`, so observation latency and lookup costs are real. This is an external-operation reconciliation reference using existing primitives, not a general event-driven await facility, scheduling platform or arbitrary Java call-stack continuation. For ordinary asynchronous business progress with an explicit durable Wait and callback, see the [asynchronous business operation example](../../../examples/durable-async-operation-standalone/README.md).
