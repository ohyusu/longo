# Standalone consumer of native asynchronous business operations

English | [简体中文](README.zh.md)

This project demonstrates how to compose a recoverable asynchronous business operation with the public CF `Effect → Wait → Effect` protocol. Each native Run carries one business operation. It changes neither Longo's Agent Frame, fixed graphs nor synchronous `DurableToolExecutor` contract, and introduces no second execution queue or scheduler.

The execution state of ordinary pending business is native `WAITING`. The example does not encode normal business pending as `ToolResult.UNKNOWN` or poll ordinary progress with a recovery reconciler.

## Composition and authorities

| Phase | Native or business authority | Facts |
| --- | --- | --- |
| prepare Effect | CF original Run / Effect; application business ledger | Freeze request, implementation digest, Tool call identity and absolute deadline; stable operationId binds original Run, prepare Effect and request digest |
| Native Wait | CF PostgreSQL Store | Wait and WAIT_COMMITTED Outbox commit together; no external business admission before successful registration |
| Outbox delivery | CF publisher; example business target | Replay original eventId; target deduplicates by original operationId and checks current business permission and frozen deadline at actual admission |
| Business completion callback | Authenticated application integration entry | First retain immutable receipt; verify Run, operation, request and result digests; Wait token is encrypted and not exposed in logs |
| completeWait | CF Store | Use expectedRunId + original Wait token; identical payload replay is idempotent, conflict rejects, deadline determined by authoritative database time obtained by Store |
| adopt Effect | CF original adoption Effect; application business ledger | Adopt original receipt only; restart replays existing adoption fact; TIMED_OUT does not adopt late result |

`OperationProtocol` uses immutable Java records and length-prefixed SHA-256 input encoding to prevent delimiter ambiguity. Encoder uses REPORT to reject isolated surrogates; input also rejects NUL that PostgreSQL text cannot retain. Valid Unicode sequences remain unchanged, without normalization. Wait payload carries only receipt digest; complete business evidence remains in application ledger. Each Effect validates actual `EffectInvocation.current()` Run / Effect identity. Ordinary applications cannot construct dispatch context by directly invoking an action.

The example PostgreSQL business ledger acts as a **locally controlled business service**. Durable admission means accepted/pending, and only callback records terminal business content. It is not third-party SaaS and proves no external system's idempotency or exact recovery capability. Production integration must ensure the real target accepts stable business identity and supports lookup by original identity and receipt retention. Example operationId binds the same native Run / prepare Effect, deduplicating only replay of that occurrence; another Run produces another operationId. Cross-Run refunds, invoices and other deduplication require a separate domain business intent key, not an exactly-once promise inferred from the example hash.

`implementationDigest` is an application-supplied frozen declaration. The example does not automatically calculate or prove the deployment JAR content digest. Production Host must bind it to exact version/artifact resolution and release policy.

## Independent build and acceptance

Requires JDK 17+, matching installed CF artifacts and a dedicated PostgreSQL database. This project inherits neither Longo reactor nor reactor target/classes on classpath.

```sh
mvn -o -B -ntp package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
export ASYNC_EXAMPLE_JDBC_URL='jdbc:postgresql://127.0.0.1:5432/your_dedicated_database'
export ASYNC_EXAMPLE_JDBC_USER='your_database_user'
# Supply ASYNC_EXAMPLE_JDBC_PASSWORD through the protected environment.
python3 verify.py
```

`verify.py` generates one random AES-256 key for this controlled acceptance, passes it only through environment to its twelve independent JVMs, and never prints it. Production applications supply stable `ASYNC_EXAMPLE_KEY_BASE64` configuration and retain it through all historical Wait recovery windows. Do not substitute a one-time random test key for production key lifecycle.

Independent POM explicitly enables `maven.compiler.parameters=true` to preserve method parameter names required by CF named Action binding.

Four basic JVMs execute migrate, prepare, resume and boundary respectively. After Wait registration, prepare simulates lost business admission ACK and lets native Outbox redeliver. It then closes the original Engine, first recording a timely completed but not yet adopted Wait. Resume recovers from the same PostgreSQL facts, completes replay after database time reaches original deadline and exercises adversarial late callbacks. Another original receipt is committed before native Wait completion, then the original JVM exits, verifying recovery in that window cannot promote timeout into completion. Boundary delays actual committed notification until after original deadline before first delivery, confirming zero initial business dispatch. No old Run is recreated.

### Actual process-crash matrix for Effect commit and ACK

Migrate verifies actual PostgreSQL two-thread preparation race: two different Prepared values for the same Run enter the ledger concurrently; unique constraint selects one winner. The other must receive a domain identity rejection, with original request, dispatch count and adoption facts unchanged. Database connection failures, timeout and similar failures still fail acceptance. This tests ledger identity contract, not native Action invocation count.

Then `EffectCrashProbe` starts one fault JVM and one fresh recovery JVM for each row:

| Original Effect | Exact exit point | Recovery requirement |
| --- | --- | --- |
| prepare | `store.prepare` has committed and returned; Action has not returned | Native lease expiry produces UNKNOWN; frozen RETRY schedules second invocation of same Effect, returning original Prepared |
| adopt | `store.adopt` has committed and returned; Action has not returned | Second invocation of same original Effect returns original Outcome; initial business admission remains once |
| prepare | Actual PostgreSQL `recordEffectResult` returned ACCEPTED; worker has not received ACK | Original canonical result unchanged; one prepare invocation; use original Prepared to create or recover sole Wait |
| adopt | Actual PostgreSQL `recordEffectResult` returned ACCEPTED; worker has not received ACK | Original canonical result unchanged; one adopt invocation; complete original Run |

Fault entry invokes `Runtime.halt(71..74)`, without Engine close or shutdown hooks. Parent Python process checks actual exit code, child PID and unique fault record. Recovery record must also bind same Run/Effect and different JVM PID. Store wrapper delegates every call to actual PostgreSQL first and exits only after actual ACCEPTED receipt of target Run, target element and first admitted attempt; it fabricates no successful receipt and modifies no CF table.

Package-private observation interface of `OperationActions` defaults to no-op and is used only by this probe to record ACTION_ENTERED and LEDGER_COMMITTED **inside actual native invocation guard scope**. These represent adapter entry and business ledger commit respectively, not external business effect counts. Report also lists original CF attempt evidence, canonical envelope digest, exact business value digest, lease/recovery times and `EFFECT_LEASE_EXPIRED_UNKNOWN` / `EFFECT_REDISPATCH_SCHEDULED` Journal facts. First two windows must observe attempt 1→2; latter two must retain attempt 1 without reentering corresponding Action.

Fault cases retain original Worker 30-second lease and graph retry(3,100ms,30s) policy. Business deadline freezes from database time before new Run creation with a 180-second budget; recovery does not extend it. `maxRecoveryDuration` starts at CF's first uncertainty fact. Replay here is a short ledger Effect idempotent by original identity; normal business pending remains Wait. Acceptance does not invoke operator NOT_EXECUTED resolution, forge current invocation scope or create a recovery scheduler. If original policy budget is exhausted and enters review, the test fails without unauthorized redispatch.

Report field `wait_before_restart` is sampled before recovery JVM starts CF workers. For an existing Wait, compare Wait, event and token digest identities. Without an existing Wait, create only one Wait from original canonical Prepared.

`ledger_adoption_replay_identity_verified` checks adoption identity when directly replaying the business ledger. `effect_crash_phases` separately records native Effect crash/recovery results.

Deadline judgment checks actual CF `resolved_at / due_at`, not completion of `Thread.sleep` as evidence of timely completion or timeout. Polling only waits for database facts, with bounded waits. Default frozen window is 60 seconds. Slow machines can set `ASYNC_EXAMPLE_DEADLINE_SECONDS` to 20–180; restart still reuses original value.

Machine-readable `summary.json` and raw stage logs remain under `target/async-evidence/<batch>/`. Script reports passing only when all four basic processes, four fault processes with designated exit codes and four recovery processes meet expectations, and all 30 basic checks, 1 ledger concurrency check and 22 native fault checks appear exactly once. Original business ledger and CF Runs remain in the dedicated database for inspection; example never automatically clears the database.

### Independent deadline contract gate

`Request.deadline` calls public `DurableScheduleTime.requireWaitDeadlineAt` at construction, accepting only whole-millisecond Instant within closed range `1000-01-01T00:00:00Z` through `9999-12-31T23:59:59.499Z`. This range is CF's public scheduling contract, not physical PostgreSQL storage limit. Rejection precedes native Run admission and prepare ledger commit. Valid Instant is neither replaced nor normalized; v1 request fields and digest input bytes remain unchanged.

After independent build above and dedicated PostgreSQL configuration, run:

```sh
python3 verify-deadline.py
```

Script starts two JVMs. Contract check covers both boundary values, Epoch, out-of-range, submillisecond precision and null inputs. Native check verifies earliest valid request times out with zero business admissions, and latest valid request enters WAITING and completes once through original callback. Invalid requests reject before creating Run or writing business ledger.

For both boundary values tests compare business deadline and native Wait due_at using SQL epoch and JDBC 4.2 UTC reads. Contract and database stages also compare request identity, encoding and digest. Raw logs and `summary.json` reside at `target/deadline-evidence/<batch>/`.

### Controlled gate for response failure before/after callback commit

`verify-callback-ack.py` retains two discriminating windows. Each runs setup, fault and recover in independent JVMs, six in total. Setup freezes original 30-second deadline from database time, registers real Wait and admits business once, then closes workers normally. Fault JVM's Engine only accepts commands and starts no workers, avoiding conflating callback boundary with concurrent adopt uncertainty.

| Window | Dedicated test exception location | New-JVM replay after original deadline |
| --- | --- | --- |
| before-native | Actual `OperationStore.complete` committed business receipt and entered Engine proxy, but has not called actual `completeWait` | Original Wait was still ACTIVE; actual completion request commits TIMED_OUT then returns INVALID_WAIT_TOKEN; retain receipt but do not adopt content |
| after-native | After actual Engine `completeWait` returns normally, read original Wait's persisted COMPLETED, resolvedAt and canonical result envelope, then throw test exception into callback stack | Replay same canonical result while original Run / Wait facts remain queryable; original completion time and all result bytes unchanged; ultimately adopt original receipt |

Fault main catches only dedicated `SimulatedCallbackResponseFailure`. SQL, native, assertion or resource closure failure fails the gate. Tested callback does not return successfully; main then releases resources normally and returns. Parent script confirms actual JVM exit before starting recovery JVM. Expected exit code of all six JVMs is 0, explicitly recorded as `fault=simulated_callback_response_failure`, `forceful_process_death=false`. Gate neither forcibly terminates processes nor claims real network disconnection, JDBC commit exception or sudden process death. Those fault models cannot use evidence of this controlled response exception as a substitute.

Both fault points must be observed by database time before original deadline. Recovery reads original Wait/receipt before starting workers, then waits for authoritative database time to reach original deadline and replays original receipt. CF deadline decision uses `resolvedAt` sampled after Store acquires original Run / Wait locks, not physical transaction completion. Completed-Wait replay guarantee applies only within retention window where original Run and completion fact remain queryable; it provides no permanent callback receipt.

Gate compares original Run, Prepared, requestDigest, waitId, tokenDigest, eventId, deadline, resolvedAt and actual `cf_durable_wait.result_envelope` across JVMs. Decode actual envelope payload to verify receiptDigest and compare all canonical bytes. Wrong Run and conflicting receipt must reject at business ledger with original facts unchanged and zero native calls. This proves application identity gate, not execution of native WAIT_COMPLETION_MISMATCH branch. Recovery adopts once along original Run; original prepare is not reentered, business admission remains 1 and no UNKNOWN or Effect redispatch occurs.

Use a new dedicated PostgreSQL database, complete independent build and run:

```sh
python3 verify-callback-ack.py
```

Script generates a temporary test key passed only through environment to six JVMs. Stage logs, actual process commands/PIDs/exit codes and summary remain in `target/callback-ack-evidence/<batch>/`. All waits are bounded. Parent-script timeout records the PID still needing verification and stops later stages, without forcefully terminating child processes. This gate is independent of original 53 checks and deadline gate; it neither runs nor recounts those historical checks. Target remains a local ledger fixture without real SaaS side effects.

## Semantic boundaries

- Wait timeout means only that the observation window ended. It proves neither external nonexecution, execution failure nor cancellation. Late business receipts remain retained but cannot overwrite TIMED_OUT adoption.
- A timely completed Wait adopts original receipt even after late recovery, without readjudicating historical deadline by recovery time or renewing later execution authorization.
- Wait token is a bearer capability. AES-GCM associated data binds Run, operation, event and Wait identity. Real callback ingress must still authenticate/authorize user and tenant. Example exposes trusted application methods only, not anonymous HTTP callback.
- Native cancellation is cooperative and does not automatically undo work already accepted by external business. Target permissions, cancellation, idempotency and compensation remain business authority responsibilities.
- Native Outbox delivers at least once. Example proves local business ledger admits original operation once under duplicate delivery and ACK loss, not exactly-once across arbitrary third-party systems.
- CF and example tables use separate migration histories. Business code modifies no CF internal table. Acceptance uses read-only SQL to verify native Wait decisions, Effect/attempt and Journal facts. Added V2 probe table is application-owned observation only.
- Arbitrary synchronous Longo Tool executors **do not automatically suspend durably**. To let existing Tools return pending directly, evolve Continuation / typed native state, both fixed graphs, Host callback entry and public binding together, and verify ExecutionRequirement version constraints. Explicitly advance Frame schema only when fields or semantics actually change. See [asynchronous business composition boundary](../../integrations/compileflow/longo-durable/ASYNC_BUSINESS_OPERATIONS.md).
