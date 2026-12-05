package example;

import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import example.EffectCrashEvidence.*;
import example.OperationProtocol.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;
import static example.AsyncOperationMain.*;
import static example.EffectCrashEvidence.require;

/** Test-only process driver; it neither schedules recovery nor mutates CF tables. */
public final class EffectCrashProbe implements OperationActions.Observation {
    private final OperationStore ledger;
    private final EffectCrashEvidence evidence;
    private final Scenario scenario;
    private final String runId;
    private final boolean crash;

    private EffectCrashProbe(OperationStore ledger, EffectCrashEvidence evidence, Scenario scenario,
            String runId, boolean crash) {
        this.ledger = ledger; this.evidence = evidence; this.scenario = scenario; this.runId = runId; this.crash = crash;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Usage: <crash|recover> <batch UUID> <case>");
        String phase = args[0];
        String batch = UUID.fromString(args[1]).toString();
        Scenario scenario = Scenario.parse(args[2]);
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(required("ASYNC_EXAMPLE_JDBC_URL"));
        source.setUser(required("ASYNC_EXAMPLE_JDBC_USER"));
        source.setPassword(System.getenv().getOrDefault("ASYNC_EXAMPLE_JDBC_PASSWORD", ""));
        source.setConnectTimeout(5); source.setSocketTimeout(10);
        OperationStore ledger = new OperationStore(source,
                new SecretKeySpec(Base64.getDecoder().decode(required("ASYNC_EXAMPLE_KEY_BASE64")), "AES"));
        EffectCrashEvidence evidence = new EffectCrashEvidence(source);
        if (phase.equals("crash")) {
            // The original 30-second native lease is unchanged. No clock or persisted deadline is rewritten.
            Request request = request(ledger.now().plusSeconds(180).truncatedTo(ChronoUnit.MILLIS), scenario.id);
            remember(source, batch + "/" + scenario.id, request);
            EffectCrashProbe probe = new EffectCrashProbe(ledger, evidence, scenario, request.runId(), true);
            try (DurableProcessEngine engine = probe.engine(source)) {
                engine.start(new ProcessRunId(request.runId()), DEFINITION, Map.of("request", request));
                engine.startWorkers();
                if (scenario.element.equals("adopt")) {
                    awaitAccepted(ledger, request.runId());
                    Prepared prepared = ledger.snapshotByRun(request.runId()).orElseThrow().prepared();
                    ledger.complete(engine, request.runId(), Receipt.of(prepared, result(scenario)));
                }
                await(Duration.ofSeconds(90), () -> false, "Fault probe failed to halt the actual JVM");
            }
        } else if (phase.equals("recover")) {
            String originalRun = scenarioRun(source, batch + "/" + scenario.id);
            new EffectCrashProbe(ledger, evidence, scenario, originalRun, false).recover(source);
        } else throw new IllegalArgumentException("Unknown crash-probe phase");
    }

    private DurableProcessEngine engine(DataSource source) {
        DurableStore delegate = new PostgresDurableStore(source);
        DurableStore observed = (DurableStore) Proxy.newProxyInstance(DurableStore.class.getClassLoader(),
                new Class<?>[] {DurableStore.class}, (proxy, method, arguments) -> {
                    final Object returned;
                    try { returned = method.invoke(delegate, arguments); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                    // Every provider operation has already executed on the real PostgreSQL Store.
                    if (method.getName().equals("claimEffect") && returned instanceof Optional<?> optional
                            && optional.orElse(null) instanceof DurableStore.EffectClaim claim && matches(claim)
                            && claim.operation() == DurableStore.EffectOperation.RECONCILE) {
                        require(claim.recoveryPlan().mode() == EffectRecoveryPlan.Mode.RETRY && claim.unknownSince() != null,
                                "Recovery did not originate from the original uncertain RETRY occurrence");
                        evidence.claim("RECOVERY_CLAIM", claim, null, null);
                    }
                    if (method.getName().equals("recordEffectResult")
                            && arguments[0] instanceof DurableStore.EffectClaim claim && matches(claim)) {
                        require(returned == DurableStore.EffectResultReceipt.ACCEPTED,
                                "The real provider did not accept the original native result");
                        DurableStore.Envelope result = (DurableStore.Envelope) arguments[1];
                        DurableStore.EffectResultEvidence retained = delegate.findEffectResultEvidence(claim.lease()).orElseThrow();
                        require(retained.receipt() == DurableStore.EffectResultReceipt.ACCEPTED
                                && Arrays.equals(retained.result().payload(), result.payload()),
                                "ACCEPTED was not backed by the original persisted attempt evidence");
                        Object businessValue = committedValue();
                        evidence.claim("NATIVE_ACCEPTED", claim, businessValue, result.payload());
                        if (crash && scenario.nativeAck) {
                            require(claim.dispatchAttempts() == 1, "Fault injection missed the first native attempt");
                            NativeEffect canonical = evidence.effect(runId, scenario.element);
                            require(canonical.status().equals("COMPLETED") && canonical.resultDigest() != null,
                                    "Native canonical result was not committed before ACK-loss halt");
                            halt();
                        }
                    }
                    return returned;
                });
        return AsyncOperationMain.engine(ledger, new OperationActions(ledger, this), observed);
    }

    @Override public void entered(String element, EffectInvocation invocation) {
        if (matches(element, invocation)) evidence.action("ACTION_ENTERED", element, invocation, null);
    }

    @Override public void committed(String element, EffectInvocation invocation, Object value) {
        if (!matches(element, invocation)) return;
        require(value.equals(committedValue()), "Returned business value differs from its committed original ledger");
        if (crash) verifyInvocationIdentity(invocation);
        evidence.action("LEDGER_COMMITTED", element, invocation, value);
        if (crash && !scenario.nativeAck) {
            NativeEffect original = evidence.effect(runId, element);
            require(original.status().equals("RUNNING") && original.dispatchAttempts() == 1
                    && original.resultDigest() == null, "Native result was accepted before the pre-return crash");
            List<Attempt> attempts = begunDispatches(original.effectId());
            require(attempts.size() == 1 && attempts.get(0).resultDigest() == null,
                    "Original attempt unexpectedly had native result evidence before Action return");
            halt();
        }
    }

    /** Exercise the real, admitted scope; arbitrary caller IDs never reach a business-ledger write. */
    private void verifyInvocationIdentity(EffectInvocation invocation) {
        OperationActions guarded = new OperationActions(ledger);
        Prepared prepared = ledger.snapshotByRun(runId).orElseThrow().prepared();
        Request request = prepared.request();
        Request foreign = new Request(UUID.randomUUID().toString(), request.toolCallId(), request.toolName(),
                request.input(), request.implementationDigest(), request.deadline());
        if (scenario.element.equals("prepare")) {
            reject(() -> guarded.prepare(foreign, invocation.effectId()), "Real prepare scope accepted another Run");
            reject(() -> guarded.prepare(request, UUID.randomUUID().toString()), "Real prepare scope accepted another Effect");
        } else {
            Prepared foreignPrepared = Prepared.of(foreign, prepared.prepareEffectId());
            Receipt receipt = Receipt.of(prepared, result(scenario));
            reject(() -> guarded.adopt(foreignPrepared, WaitOutcome.COMPLETED, receipt.receiptDigest(), invocation.effectId()),
                    "Real adopt scope accepted another Run");
            reject(() -> guarded.adopt(prepared, WaitOutcome.COMPLETED, receipt.receiptDigest(), UUID.randomUUID().toString()),
                    "Real adopt scope accepted another Effect");
        }
    }

    private void recover(DataSource source) throws Exception {
        OperationStore.Snapshot originalLedger = ledger.snapshotByRun(runId).orElseThrow();
        Prepared originalPrepared = originalLedger.prepared();
        NativeEffect before = evidence.effect(runId, scenario.element);
        List<Event> enteredBefore = evidence.events(runId, scenario.element, "ACTION_ENTERED");
        List<Event> committedBefore = evidence.events(runId, scenario.element, "LEDGER_COMMITTED");
        require(enteredBefore.size() == 1 && committedBefore.size() == 1, "Crash did not retain exactly one initial invocation");
        Event first = enteredBefore.get(0);
        require(first.pid() != ProcessHandle.current().pid() && first.attempt() == 1
                && first.effectId().equals(before.effectId()), "Recovery did not use a fresh JVM and the original Effect");
        require(committedBefore.get(0).valueDigest().equals(EffectCrashEvidence.valueDigest(committedValue())),
                "Business commit fact changed before restart");
        require(before.dispatchAttempts() == 1, "The halted attempt was silently redispatched before recovery");
        List<Attempt> initialAttempts = begunDispatches(before.effectId());
        require(initialAttempts.size() == 1 && initialAttempts.get(0).tokenFingerprint().equals(first.tokenFingerprint()),
                "Invocation observation is not the original begun native attempt");
        Optional<WaitFact> waitBefore = evidence.waitFact(runId);
        if (scenario.nativeAck) {
            require(before.status().equals("COMPLETED") && before.resultDigest() != null
                    && "ACCEPTED".equals(initialAttempts.get(0).receipt())
                    && before.resultDigest().equals(initialAttempts.get(0).resultDigest()),
                    "Lost ACK was not backed by a canonical native result");
            require(evidence.events(runId, scenario.element, "NATIVE_ACCEPTED").size() == 1,
                    "The real ACCEPTED boundary was not observed before halt");
        } else {
            require(before.status().equals("RUNNING") && before.resultDigest() == null
                    && initialAttempts.get(0).resultDigest() == null,
                    "Pre-return crash already had a native result; it is not the claimed uncertainty window");
        }
        if (scenario.element.equals("adopt")) {
            require(originalLedger.adopted().isPresent() && originalLedger.dispatchCount() == 1,
                    "Adopt crash lost the original adopted business fact");
            assertNativeWait(source, runId, WaitOutcome.COMPLETED);
        }

        try (DurableProcessEngine engine = engine(source)) {
            // No start(new Run), resolveEffect, claimed non-execution, or manual recovery writes.
            engine.startWorkers();
            if (scenario.element.equals("prepare")) {
                awaitAccepted(ledger, runId);
                ledger.complete(engine, runId, Receipt.of(originalPrepared, result(scenario)));
            }
            await(Duration.ofSeconds(85), () -> succeeded(engine, runId), "Original native recovery did not complete");
            Outcome outcome = outcome(engine, runId);
            Receipt receipt = Receipt.of(originalPrepared, result(scenario));
            require(outcome.equals(new Outcome(originalPrepared.operationId(), originalPrepared.request().requestDigest(),
                    WaitOutcome.COMPLETED, receipt.receiptDigest(), receipt.result())), "Native recovery changed the original result");
            OperationStore.Snapshot afterLedger = ledger.snapshotByRun(runId).orElseThrow();
            require(afterLedger.prepared().equals(originalPrepared)
                    && afterLedger.prepared().request().deadline().equals(originalPrepared.request().deadline())
                    && afterLedger.dispatchCount() == 1 && afterLedger.adopted().orElseThrow().equals(outcome),
                    "Recovery changed preparation, deadline, adoption, or business acceptance count");
            assertNativeWait(source, runId, WaitOutcome.COMPLETED);
            WaitFact afterWait = evidence.waitFact(runId).orElseThrow();
            require(afterWait.dueAt().equals(originalPrepared.request().deadline()) && afterWait.eventId() != null,
                    "Wait lost its original frozen deadline or notification");
            waitBefore.ifPresent(original -> require(original.waitId().equals(afterWait.waitId())
                    && original.tokenDigest().equals(afterWait.tokenDigest())
                    && Objects.equals(original.eventId(), afterWait.eventId()), "Original Wait identity changed after restart"));

            NativeEffect after = evidence.effect(runId, scenario.element);
            List<Event> entered = evidence.events(runId, scenario.element, "ACTION_ENTERED");
            List<Event> committed = evidence.events(runId, scenario.element, "LEDGER_COMMITTED");
            int expectedAttempts = scenario.nativeAck ? 1 : 2;
            require(before.effectId().equals(after.effectId()) && before.inputDigest().equals(after.inputDigest())
                    && after.status().equals("COMPLETED") && after.resultDigest() != null
                    && after.dispatchAttempts() == expectedAttempts && after.reviewReason() == null,
                    "Recovery changed native occurrence/input or used an unexpected recovery path");
            require(entered.size() == expectedAttempts && committed.size() == expectedAttempts,
                    "Actual Action entries differ from the admitted native dispatch count");
            for (int i = 0; i < expectedAttempts; i++) {
                require(entered.get(i).attempt() == i + 1 && entered.get(i).effectId().equals(before.effectId())
                        && committed.get(i).valueDigest().equals(committedBefore.get(0).valueDigest())
                        && entered.get(i).inputDigest().equals(before.inputDigest()),
                        "Redispatch did not preserve the original Effect, exact input, or business output");
            }
            List<Attempt> finalAttempts = begunDispatches(before.effectId());
            require(finalAttempts.size() == expectedAttempts, "Unexpected begun native dispatch attempts");
            for (Attempt attempt : finalAttempts) require(attempt.inputDigest().equals(before.inputDigest())
                    && !attempt.conflictingResult() && !attempt.notExecuted(), "Attempt input/proof was changed");
            require(finalAttempts.stream().filter(attempt -> "ACCEPTED".equals(attempt.receipt())
                    && after.resultDigest().equals(attempt.resultDigest())).count() == 1,
                    "Original occurrence lacks exactly one accepted canonical result");
            Map<String, Long> journal = evidence.journal(runId);
            List<Event> recovery = evidence.events(runId, scenario.element, "RECOVERY_CLAIM");
            if (scenario.nativeAck) {
                require(before.resultDigest().equals(after.resultDigest()) && recovery.isEmpty()
                        && journal.getOrDefault("EFFECT_LEASE_EXPIRED_UNKNOWN", 0L) == 0
                        && journal.getOrDefault("EFFECT_REDISPATCH_SCHEDULED", 0L) == 0,
                        "An accepted native result was recovered by redispatching its Action");
            } else {
                require(recovery.size() == 1 && recovery.get(0).unknownSince() != null
                        && !recovery.get(0).authorityTime().isBefore(first.leaseUntil())
                        && entered.get(1).pid() == ProcessHandle.current().pid()
                        && !entered.get(1).tokenFingerprint().equals(first.tokenFingerprint())
                        && journal.getOrDefault("EFFECT_LEASE_EXPIRED_UNKNOWN", 0L) == 1
                        && journal.getOrDefault("EFFECT_REDISPATCH_SCHEDULED", 0L) == 1,
                        "Recovery did not traverse real lease expiry, UNKNOWN, frozen RETRY, and a new admitted attempt");
            }
            require(journal.getOrDefault("EFFECT_CONFIRMED_NOT_EXECUTED", 0L) == 0,
                    "Recovery fabricated a proof of non-execution");
            if (!scenario.nativeAck) verifyLedgerRejections(originalPrepared, receipt, before.effectId());

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("phase", scenario.id); report.put("passed", true); report.put("checks", scenario.checks());
            report.put("real_postgresql", true); report.put("external_service", "local_durable_business_fixture");
            report.put("run_id", runId); report.put("operation_id", originalPrepared.operationId());
            report.put("request_digest", originalPrepared.request().requestDigest());
            report.put("deadline", originalPrepared.request().deadline()); report.put("worker_lease_seconds", 30);
            report.put("frozen_business_budget_seconds", 180); report.put("crash_exit", scenario.exit);
            report.put("crash_pid", first.pid()); report.put("recovery_pid", ProcessHandle.current().pid());
            report.put("native_before", before); report.put("native_after", after);
            report.put("action_entries", entered); report.put("business_commits", committed);
            report.put("recovery_claims", recovery); report.put("native_attempts", finalAttempts);
            report.put("wait_before_restart", waitBefore.orElse(null)); report.put("wait_after", afterWait);
            report.put("business_dispatch_count", afterLedger.dispatchCount()); report.put("journal", journal);
            System.out.println("ASYNC_EVIDENCE " + EffectCrashEvidence.json(report));
        }
    }

    private void verifyLedgerRejections(Prepared prepared, Receipt receipt, String effectId) {
        OperationStore.Snapshot original = ledger.snapshotByRun(runId).orElseThrow();
        if (scenario.element.equals("prepare")) {
            require(ledger.prepare(prepared).equals(prepared), "Exact preparation replay changed the original value");
            Request request = prepared.request();
            Request conflicting = new Request(request.runId(), request.toolCallId(), request.toolName(),
                    request.input() + ":conflict", request.implementationDigest(), request.deadline());
            reject(() -> ledger.prepare(Prepared.of(conflicting, effectId)), "Preparation replay accepted a conflicting request");
            reject(() -> ledger.prepare(Prepared.of(request, UUID.randomUUID().toString())),
                    "Preparation replay accepted a different Effect");
        } else {
            Outcome adopted = ledger.snapshotByRun(runId).orElseThrow().adopted().orElseThrow();
            require(ledger.adopt(prepared, WaitOutcome.COMPLETED, receipt.receiptDigest(), effectId).equals(adopted),
                    "Recovered adoption no longer replays exactly");
            reject(() -> ledger.adopt(prepared, WaitOutcome.TIMED_OUT, null, effectId), "Recovered adoption accepted timeout");
            reject(() -> ledger.adopt(prepared, WaitOutcome.COMPLETED, "0".repeat(64), effectId),
                    "Recovered adoption accepted another receipt");
            reject(() -> ledger.adopt(prepared, WaitOutcome.COMPLETED, receipt.receiptDigest(), UUID.randomUUID().toString()),
                    "Recovered adoption accepted another Effect");
        }
        require(ledger.snapshotByRun(runId).orElseThrow().equals(original),
                "Rejected ledger replay changed the original preparation, dispatch, receipt, or adoption");
    }

    private List<Attempt> begunDispatches(String effectId) {
        return evidence.attempts(runId, effectId).stream()
                .filter(attempt -> attempt.operation().equals("DISPATCH") && attempt.started()).toList();
    }
    private Object committedValue() {
        OperationStore.Snapshot snapshot = ledger.snapshotByRun(runId).orElseThrow();
        return scenario.element.equals("prepare") ? snapshot.prepared() : snapshot.adopted().orElseThrow();
    }
    private boolean matches(DurableStore.EffectClaim claim) {
        return runId.equals(claim.runId().value()) && scenario.element.equals(claim.elementId());
    }
    private boolean matches(String element, EffectInvocation invocation) {
        require(EffectInvocation.current().orElseThrow() == invocation, "Probe is outside the actual native invocation");
        return runId.equals(invocation.runId()) && scenario.element.equals(element);
    }
    private void halt() {
        System.out.println("ASYNC_CRASH " + EffectCrashEvidence.json(Map.of("phase", scenario.id,
                "run_id", runId, "element", scenario.element, "native_accepted", scenario.nativeAck,
                "pid", ProcessHandle.current().pid(), "expected_exit", scenario.exit)));
        System.out.flush(); System.err.flush();
        Runtime.getRuntime().halt(scenario.exit);
        throw new AssertionError("Runtime.halt returned");
    }
    private static void awaitAccepted(OperationStore ledger, String runId) throws InterruptedException {
        await(Duration.ofSeconds(85), () -> ledger.snapshotByRun(runId)
                .filter(snapshot -> snapshot.dispatchCount() == 1).isPresent(), "Original business operation was not accepted");
    }
    private static String result(Scenario scenario) { return "business-result:" + scenario.id; }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing required setting: " + name);
        return value;
    }

    enum Scenario {
        PREPARE_LEDGER("prepare-ledger", "prepare", false, 71),
        ADOPT_LEDGER("adopt-ledger", "adopt", false, 72),
        PREPARE_NATIVE("prepare-native", "prepare", true, 73),
        ADOPT_NATIVE("adopt-native", "adopt", true, 74);
        final String id; final String element; final boolean nativeAck; final int exit;
        Scenario(String id, String element, boolean nativeAck, int exit) {
            this.id = id; this.element = element; this.nativeAck = nativeAck; this.exit = exit;
        }
        static Scenario parse(String id) {
            return Arrays.stream(values()).filter(value -> value.id.equals(id)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown crash scenario"));
        }
        List<String> checks() {
            String prefix = id.replace('-', '_') + "_";
            List<String> checks = new ArrayList<>(List.of(prefix + "real_jvm_crash_boundary",
                    prefix + (nativeAck ? "canonical_result_without_action_reentry" : "same_effect_native_retry"),
                    prefix + "original_input_output_deadline_preserved", prefix + "single_wait_and_business_acceptance",
                    prefix + "native_scope_wrong_run_and_effect_rejected"));
            if (!nativeAck) checks.add(prefix + "conflicting_ledger_replay_rejected");
            return List.copyOf(checks);
        }
    }
}
