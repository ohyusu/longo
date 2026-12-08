# Real PostgreSQL child collect deadline probe

This is an independent Java 21+ JAR consumer of the published service artifact. It
uses the production public Release author, Session command authority, child target
registration, native CF Effects and Waits, PostgresChildController, and
PostgresSessionChildWakes. The provider is a deterministic, asynchronous in-process
model; no provider endpoint is contacted. No authority, receipt store, child
controller, or Wait outcome is replaced.

Build CF and Longo from the exact intended source into an isolated Maven repository
first. Install longo-service and its dependency closure there. Copy
this fixture into the owned build directory and build it using that same
repository. Run a real JAR classpath, not Maven exec, target/classes, Surefire or a
test JAR. The production OrderedRuntimeArtifacts boundary remains unchanged.

Example build shape, with task-specific absolute paths supplied by the runner:

    mvn -Dmaven.repo.local=/owned/build/m2 -f /owned/build/fixture/pom.xml package dependency:copy-dependencies -DincludeScope=runtime

Place the resulting child-collect-deadline-probe-1.0.jar and its runtime dependency
JARs under the owned runtime directory. Use the exact same ordered classpath bytes
for both crash phases. Do not use a shared target directory or shared Maven
repository. The Java executable must be Java 21 or newer; the macOS /usr/bin/java
can point to an older installation even when Maven uses a recent JDK.

## Automated conformance

`ChildCollectDeadlineConformanceTest` compiles the four consumer source files into
an independent consumer JAR and runs both INTERPRETED and COMPILED modes. It preserves
the production artifact boundary, including full resource directories when
archiving reactor output. The original deadline methods retain their four Surefire
instances. The two multi-child methods add four instances: eight ordinary scenario
executions and four abrupt-JVM recovery executions. The retained-artifact method
adds two instances, so the full class now requires all five exact methods and ten
Surefire instances. A selected-method run is evidence only for those methods; it
does not inherit the remaining deadline scenarios.

The automated runner creates a fresh UUID-named physical database for each
scenario and drops only the database it owns. Its test role therefore requires
CREATEDB; that privilege is for this isolated verification environment. The two
crash phases share their original database, checkpoint and frozen JAR classpath.
The configured base database supplies an administration connection and is never
cleaned. Runtime logs remain under
`target/surefire-reports/child-collect-deadline/`.

## Two concurrently pending children and original recovery

`MultiChildRecoveryProbe` uses two distinct target Sessions/Run identities and waits
for both actual model calls to be pending before releasing either result. It uses
the original public SUBMIT_CHILD command, production dispatch/observe/collect
receipts and Step adoption proofs. No child row, native Effect or checkpoint is
fabricated. The controlled READ tool returns a real UNKNOWN outcome in the mixed
scenario; no authority or reducer is replaced.

The normal scenarios are `both-pending`, `dispatch-ack-loss`, `mixed-unknown` and
`cancel-late`. ACK loss is thrown only after the real dispatch transaction commits.
The mixed case checks that the actual UNKNOWN tool Effect remains pending evidence
review, with no invented terminal delivery or parent adoption, while its completed
sibling retains its independent original delivery. It does not use a direct child
Session cancel command, which this target does not expose. The separate cancel-late
case accepts parent cancellation before the original pending provider responses
complete; neither late response may create a new parent adoption.

The crash pairs are `dispatch-crash-prepare/resume` and
`adoption-crash-prepare/resume`. Prepare exits with `Runtime.halt(71)`, without
orderly shutdown. Dispatch halts after the second real transaction commits and
before its ACK returns to the controller. Resume must recover the same child
commands and native dispatch occurrence. A child model in flight at abrupt death
can remain UNKNOWN: this test proves identity and no redispatch, not successful
completion. Adoption halts after both original child accepts enter a committed CF
checkpoint but before the next Step selection; restart must adopt both exact
sources once, and a subsequent reopen must preserve both proof identities and
provider call counts.

Invoke the second main with `scenario runtime-mode [owned-checkpoint [original-bundle]]`:

    io.github.ohyusu.longo.durable.postgres.MultiChildRecoveryProbe

These are first-level source-free child targets, matching the public contract:
no recursive child budgets and no independent Memory/Context configuration.
Multiple pending work does not imply simultaneous tool-batch execution or scheduler
fairness under arbitrary load.

## Missing or changed original runtime JARs

The additional `originalRuntimeJarLossAndReplacementFailClosedThenOriginalRunResumes`
method runs in both native modes against real independent JAR processes and the
original database. `RetainedArtifactRecoveryProbe` first writes the original
parent and target bundles through the public `ManagedApplications.Prepared`
API, then halts the two-child run after both accepted results enter a committed
CF checkpoint but before parent adoption.

The host-side test physically removes the declared SnakeYAML Engine runtime
JAR while leaving its explicit classpath entry unchanged. That dependency belongs
to the actual Skills closure; this JSON-only fixture does not load a skill before
the public artifact guard. No dependency is added for this test. A new process must reach
`ManagedApplications.load` and receive the production complete-JAR guard's
specific refusal. It then restores those exact bytes and replaces the consumer
application JAR with a valid JAR that retains the entrypoint classes but adds one
resource. Another new process must receive the production manifest mismatch
refusal. A missing main class or an unrelated load failure cannot satisfy either
assertion. Both refusal phases run before any database/worker is opened and leave
the original Run, Effect, child-work, receipt and revision-fact snapshots unchanged.

The test finally restores the original application bytes and uses public `load`
on the same two persisted bundles, rather than preparing a new Release. The
original parent and two child Runs resume; both original child sources are adopted
once with the existing proof and provider-call assertions. The original checkpoint
and both manifest files must remain byte-for-byte unchanged.

This verifies the runtime/bundle contract and host-supplied restoration. The
framework validates the retained original closure; it does not locate, download,
repair, or retain an unavailable runtime JAR for the host. The host must keep the
ordered runtime artifacts, bundles, database and original keys needed for recovery.

## Environment

- LONGO_DURABLE_TEST_URL: explicit, isolated PostgreSQL JDBC URL on 127.0.0.1 with an
  explicit port. The probe applies the production CF, Longo evidence, and Session
  migrations to this database.
  Use a fresh database for each scenario and for every new attempt. A database is
  bound to its original application execution domain; the probe never resets or
  relaxes that binding. Only an original restart or the matching crash-resume
  phase reuses the same database.
- LONGO_DURABLE_TEST_USER: test database role, default postgres.
- LONGO_DURABLE_TEST_PASSWORD: test database password, default empty.

The probe never prints these values. Its fixed material/inbox key belongs only to
this isolated fixture and lets the second process read the same original
encrypted evidence. No deployment key or provider credential is read.

## Executable scenarios

Main class:

    io.github.ohyusu.longo.durable.postgres.ChildCollectDeadlineProbe

Arguments:

    late-wake INTERPRETED
    observe-ack-loss INTERPRETED
    parent-lock INTERPRETED
    expired-receipt INTERPRETED
    settled-work INTERPRETED
    clock-regression INTERPRETED
    deadline-equality INTERPRETED

Replace INTERPRETED with COMPILED to exercise the other native execution mode.
A successful scenario emits exactly one PASS line naming that scenario and its
original Run. Missing setup or any failed assertion produces a nonzero exit.

| Scenario | Actual injected failure | Required assertions |
| --- | --- | --- |
| late-wake | Only native collect-notification connection opens are refused; controller notifications and original observe transactions continue. | Original DELIVERED receipt time is strictly before D; actual native Wait evidence remains TIMED_OUT; original production collect receipt succeeds with the exact original delivery; next real parent model input contains that delivery; exact original adoption and command identity survive restart. |
| observe-ack-loss | The real observe connection commits first, then the proxy throws one SQLException before returning the ACK. | Fault counter is exactly one; retained original observedAt, effect identity and delivery are recovered; the same late-wake assertions pass. |
| parent-lock | A separate PostgreSQL transaction holds the parent head lock across D. After D, the probe follows PostgreSQL’s live blocker chain from the original observer to that transaction and verifies that the observer’s current wait began before D. | The original observedAt is sampled after the lock is acquired and is at or after D. Collection is unavailable and creates no adoption. |
| expired-receipt | Observe waits before opening its database connection, allowing the real collect occurrence to expire first. | A later original DELIVERED transaction cannot replace the existing expired collect receipt; no adoption appears; explicit settlement closes required work. |
| settled-work | An on-time original delivery is explicitly settled before collect accepts it. | Settlement remains authoritative; collect returns CHILD_WORK_NOT_ADOPTED and creates no adoption. |
| clock-regression | Exactly one original parent-observation clock read is replaced with D + 1 ms. All other database/CF clocks and normal notification delivery remain real. | The production receipt retains the injected observation time, actual CF completes before D with COMPLETED, and the business collect still expires without adoption. The clock injection counter must be exactly one. |
| deadline-equality | The same controlled clock-read injection is exactly D. | Native CF still completes before D with COMPLETED, but business collect expires because eligibility requires strictly earlier than D; no adoption appears. |

Every deadline is an original absolute business deadline and is never rewritten.
The transport, lock and restart scenarios use actual database clock reads.
clock-regression and deadline-equality are explicitly controlled observation-clock
injections at the original read, before the real production receipt is committed;
they change no system clock and edit no committed receipt. Exact equality at D is
covered by this controlled read, not by a claim of coincident real clock timing.

The successful late-wake cases also validate the actual database pair and
write-once constraints on delivery_ref and delivery_effect_id. Missing-original-
receipt validation invokes the real production evidence reader against the
actual produced work/request inside a transaction that temporarily deletes only
the exact original observe receipt and is always rolled back. This is an
integrity fault test, separate from the end-to-end scheduling cases.

The late-wake cases clean consumed native occurrences through the official
PostgresDurableStore.purgeConsumedOccurrences(Duration.ZERO, 100) maintenance API,
with a bounded retry while the actual Outbox pump settles eligible notifications.
The fixture verifies the original Run has no remaining Wait rows and then reopens
the same original application, target scope, command bytes and material key. It
never uses raw Wait DELETE, changes consumed_at/Outbox state, grants a retention
acknowledgement, disables a trigger, or sets a private protocol flag. An unmet
production retention gate fails this check instead of being bypassed.

This establishes original evidence and command replay after consumed-occurrence
retention and orderly reconstruction; the separate crash phases below establish
actual process death recovery. Native timeout assertions read both the Longo inbox
and the exact original CF Wait row (identity, due_at, resolution_kind, resolved_at)
before cleanup.

## Abrupt JVM death and a second JVM

Use the same probe JAR, dependencies, order, Java runtime mode, database and
environment for both phases:

    java -cp <exact-ordered-jars> io.github.ohyusu.longo.durable.postgres.ChildCollectDeadlineProbe crash-prepare /owned/build/child-checkpoint.json INTERPRETED

The checkpoint destination must not exist. The first JVM generates the complete
public parent/child chain, proves the original parent DELIVERED receipt committed
before D, proves a real collect notification was blocked and the collect receipt
does not yet exist, forces the checkpoint file to disk, and calls
Runtime.halt(71). Exit 71 is the expected result. This bypasses application close
and all shutdown hooks; it is an abrupt JVM death, not orderly reconstruction or
a simulated commit ACK loss.

The checkpoint contains only original test identities, command bytes and evidence
references, without database credentials or material key bytes. Preserve the
first JVM log and checkpoint. After the original deadline, start the second JVM:

    java -cp <exact-ordered-jars> io.github.ohyusu.longo.durable.postgres.ChildCollectDeadlineProbe crash-resume /owned/build/child-checkpoint.json INTERPRETED

The second JVM refuses a changed Release digest, runtime mode, target binding or
parent scope. It recovers the same original Run and original observe receipt,
requires the real TIMED_OUT Wait and successful collect of the original on-time
delivery, verifies the next parent model input, and replays the original child
command without dispatching another original provider request. The model
counters make an unexpected child redispatch fail. Success emits PASS
crash-resume and exits zero.

This fixture does not qualify unrelated external provider write effects,
multi-node failover, retention scheduling, live permission revocation or a
cancel/settle race. Existing focused contracts and additional scenarios own those
claims.
