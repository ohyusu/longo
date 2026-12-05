package example;

import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.error.DurableErrorCode;
import com.alibaba.compileflow.durable.api.error.DurableProcessException;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import com.alibaba.compileflow.durable.spi.store.DurableStore.Envelope;
import example.EffectCrashEvidence.NativeEffect;
import example.OperationProtocol.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.spec.SecretKeySpec;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import static example.AsyncOperationMain.*;
import static example.EffectCrashEvidence.require;

/** Controlled response-failure gate. Every JVM exits normally; no abrupt process death is injected. */
public final class CallbackAckGate {
    private static final Duration BOUND = Duration.ofSeconds(65);
    private final PGSimpleDataSource source;
    private final OperationStore ledger;
    private final EffectCrashEvidence facts;
    private final String batch;
    private final String scenario;
    private final boolean afterNative;

    private CallbackAckGate(String batch, String scenario) {
        this.batch = UUID.fromString(batch).toString();
        require(Set.of("before-native", "after-native").contains(scenario), "Unknown callback case");
        this.scenario = scenario; this.afterNative = scenario.equals("after-native");
        source = new PGSimpleDataSource();
        source.setURL(required("ASYNC_EXAMPLE_JDBC_URL")); source.setUser(required("ASYNC_EXAMPLE_JDBC_USER"));
        source.setPassword(System.getenv().getOrDefault("ASYNC_EXAMPLE_JDBC_PASSWORD", ""));
        source.setConnectTimeout(5); source.setSocketTimeout(10);
        ledger = new OperationStore(source,
                new SecretKeySpec(Base64.getDecoder().decode(required("ASYNC_EXAMPLE_KEY_BASE64")), "AES"));
        facts = new EffectCrashEvidence(source);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Usage: <setup|fault|recover> <batch UUID> <case>");
        CallbackAckGate gate = new CallbackAckGate(args[1], args[2]);
        Map<String, Object> evidence = switch (args[0]) {
            case "setup" -> gate.setup();
            case "fault" -> gate.fault();
            case "recover" -> gate.recover();
            default -> throw new IllegalArgumentException("Unknown callback phase");
        };
        // The phase methods have closed their Engines before reporting success or returning from main.
        evidence.put("phase", args[0]); evidence.put("batch", gate.batch); evidence.put("case", gate.scenario);
        evidence.put("passed", true); evidence.put("jvm_pid", ProcessHandle.current().pid());
        evidence.put("forceful_process_death", false); evidence.put("engine_resources_closed", true);
        evidence.put("runtime", Map.of("java.version", System.getProperty("java.version"),
                "os.arch", System.getProperty("os.arch"), "java.home", System.getProperty("java.home")));
        System.out.println("CALLBACK_ACK_EVIDENCE " + EffectCrashEvidence.json(evidence));
    }

    private Map<String, Object> setup() throws Exception {
        Flyway.configure().dataSource(source).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        Flyway.configure().dataSource(source).defaultSchema("async_example").schemas("async_example")
                .locations("classpath:db/async-example").load().migrate();
        Instant frozenAt = ledger.now();
        Request request = request(frozenAt.plusSeconds(30).truncatedTo(ChronoUnit.MILLIS), "callback:" + scenario);
        remember(source, batch + "/" + scenario, request);
        try (DurableProcessEngine engine = engine(new OperationActions(ledger))) {
            engine.start(new ProcessRunId(request.runId()), DEFINITION, Map.of("request", request));
            engine.startWorkers();
            await(BOUND, () -> ledger.snapshotByRun(request.runId()).filter(value -> value.dispatchCount() == 1).isPresent()
                    && engine.getRun(new ProcessRunId(request.runId())).orElseThrow().status() == ProcessRunStatus.WAITING,
                    "Original Run did not reach its real Wait and first business acceptance");
        }
        Prepared prepared = prepared(request.runId());
        NativeWait wait = waitFact(request.runId());
        LedgerFact business = ledgerFact(request.runId());
        requireActive(wait); require(business.receiptDigest() == null && business.adoptEffectId() == null,
                "Setup unexpectedly received or adopted a callback");
        require(ledger.now().isBefore(request.deadline()) && effectCount(request.runId(), "adopt") == 0,
                "Setup missed the original callback window");
        NativeEffect prepare = facts.effect(request.runId(), "prepare");
        requirePrepared(prepare);
        Map<String, Object> report = common(prepared, wait, business);
        report.put("frozen_at", frozenAt); report.put("frozen_budget_seconds", 30); report.put("prepare_effect", prepare);
        report.put("workers_stopped_before_callback_jvm", true);
        return report;
    }

    private Map<String, Object> fault() throws Exception {
        String run = originalRun(); Prepared prepared = prepared(run); Receipt receipt = expectedReceipt(prepared);
        NativeWait before = waitFact(run); requireActive(before);
        require(effectCount(run, "adopt") == 0, "Adoption preceded the callback");
        AtomicInteger entries = new AtomicInteger(), delegateCalls = new AtomicInteger();
        AtomicReference<Map<String, Object>> observed = new AtomicReference<>();
        try (DurableProcessEngine delegate = engine(new OperationActions(ledger))) {
            // This command-only Engine never starts workers; callback evidence cannot be mixed with an adopt crash.
            DurableProcessEngine failing = proxy(delegate, arguments -> {
                require(entries.incrementAndGet() == 1, "Fault missed the single intended callback call");
                requireCall(arguments, run, receipt);
                LedgerFact retained = ledgerFact(run);
                requireReceipt(retained, receipt);
                NativeWait active = waitFact(run); requireActive(active); requireSameIdentity(before, active);
                if (afterNative) {
                    delegateCalls.incrementAndGet();
                    ProcessRun returned = delegate.completeWait((ProcessRunId) arguments[0], (WaitToken) arguments[1],
                            Map.of("receiptDigest", receipt.receiptDigest()));
                    require(returned.runId().value().equals(run), "Delegate returned another Run");
                }
                NativeWait atFault = waitFact(run);
                if (afterNative) requireCompleted(atFault); else requireActive(atFault);
                requireSameIdentity(before, atFault);
                Instant observedAt = ledger.now();
                require(observedAt.isBefore(prepared.request().deadline()), "Fault occurred after the original deadline");
                require(effectCount(run, "adopt") == 0, "Fault JVM unexpectedly ran adoption");
                Map<String, Object> record = common(prepared, atFault, ledgerFact(run));
                record.put("fault", "simulated_callback_response_failure");
                record.put("fault_point", afterNative ? "after_real_native_return_before_callback_return" : "receipt_committed_before_native_call");
                record.put("fault_observed_db_time", observedAt); record.put("delegate_calls", delegateCalls.get());
                record.put("delegate_successfully_returned", afterNative); record.put("callback_successfully_returned", false);
                record.put("workers_started", false); record.put("prepare_effect", facts.effect(run, "prepare"));
                observed.set(record);
                throw new SimulatedCallbackResponseFailure(scenario);
            });
            boolean caught = false;
            try {
                ledger.complete(failing, run, receipt);
                throw new AssertionError("Callback unexpectedly returned successfully");
            } catch (SimulatedCallbackResponseFailure expected) {
                require(expected.point.equals(scenario), "Caught another scenario's response failure"); caught = true;
            }
            require(caught && entries.get() == 1 && delegateCalls.get() == (afterNative ? 1 : 0)
                    && observed.get() != null, "Intended callback boundary was not observed");
        }
        Map<String, Object> report = observed.get();
        require(report.get("wait").equals(waitFact(run)) && report.get("business").equals(ledgerFact(run)),
                "Normal resource closure changed callback facts");
        return report;
    }

    private Map<String, Object> recover() throws Exception {
        String run = originalRun(); Prepared prepared = prepared(run); Receipt receipt = expectedReceipt(prepared);
        NativeWait before = waitFact(run); LedgerFact retained = ledgerFact(run); requireReceipt(retained, receipt);
        if (afterNative) requireCompleted(before); else requireActive(before);
        require(effectCount(run, "adopt") == 0, "A worker adopted before the recovery phase");
        NativeEffect prepareBefore = facts.effect(run, "prepare"); requirePrepared(prepareBefore);
        AtomicInteger prepareEntries = new AtomicInteger(), adoptEntries = new AtomicInteger(), nativeCalls = new AtomicInteger();
        AtomicReference<String> admittedAdoptEffect = new AtomicReference<>();
        OperationActions actions = new OperationActions(ledger, new OperationActions.Observation() {
            @Override public void entered(String element, EffectInvocation invocation) {
                require(invocation.runId().equals(run) && EffectInvocation.current().orElseThrow() == invocation,
                        "Observed another Run or a fabricated invocation");
                if (element.equals("prepare")) prepareEntries.incrementAndGet();
                else { require(element.equals("adopt"), "Unexpected Action"); adoptEntries.incrementAndGet();
                    admittedAdoptEffect.set(invocation.effectId()); }
            }
        });
        Map<String, Object> report;
        try (DurableProcessEngine delegate = engine(actions)) {
            DurableProcessEngine counted = proxy(delegate, arguments -> {
                requireCall(arguments, run, receipt); nativeCalls.incrementAndGet();
                return delegate.completeWait((ProcessRunId) arguments[0], (WaitToken) arguments[1],
                        Map.of("receiptDigest", receipt.receiptDigest()));
            });
            reject(() -> ledger.complete(counted, UUID.randomUUID().toString(), receipt), "Wrong Run callback was accepted");
            reject(() -> ledger.complete(counted, run, Receipt.of(prepared, "conflicting-callback-result")),
                    "Conflicting callback receipt was accepted");
            require(nativeCalls.get() == 0 && retained.equals(ledgerFact(run)) && before.equals(waitFact(run)),
                    "Rejected application callback reached native completion or changed committed facts");
            await(BOUND, () -> !ledger.now().isBefore(prepared.request().deadline()),
                    "Database authority time did not reach the original deadline");
            Instant replayAt = ledger.now();
            require(!replayAt.isBefore(prepared.request().deadline()), "Replay observation preceded the original deadline");
            boolean rejectedByTimeout = false;
            try { ledger.complete(counted, run, receipt); }
            catch (DurableProcessException expected) {
                require(!afterNative && expected.getErrorCode() == DurableErrorCode.INVALID_WAIT_TOKEN,
                        "Replay failed with an unexpected native error"); rejectedByTimeout = true;
            }
            require(rejectedByTimeout != afterNative && nativeCalls.get() == 1,
                    "Replay did not traverse the expected original native completion");
            NativeWait replayed = waitFact(run); requireSameIdentity(before, replayed);
            if (afterNative) require(before.equals(replayed), "ACK-loss replay changed the committed canonical Wait result");
            else requireTimedOut(replayed);
            require(retained.equals(ledgerFact(run)), "Callback replay changed the original business receipt or acceptance");
            delegate.startWorkers();
            await(BOUND, () -> succeeded(delegate, run), "Original Run did not finish after callback replay");
            Outcome adopted = outcome(delegate, run);
            Outcome expected = new Outcome(prepared.operationId(), prepared.request().requestDigest(),
                    afterNative ? WaitOutcome.COMPLETED : WaitOutcome.TIMED_OUT,
                    afterNative ? receipt.receiptDigest() : "", afterNative ? receipt.result() : "");
            require(adopted.equals(expected) && ledger.snapshotByRun(run).orElseThrow().adopted().orElseThrow().equals(expected),
                    "Recovery adopted anything other than the original native Wait decision");
            require(prepared(run).equals(prepared) && prepareEntries.get() == 0 && adoptEntries.get() == 1,
                    "Recovery replaced the original preparation or repeated its Action");
            NativeEffect prepareAfter = facts.effect(run, "prepare"), adopt = facts.effect(run, "adopt");
            require(prepareBefore.equals(prepareAfter) && adopt.status().equals("COMPLETED") && adopt.dispatchAttempts() == 1
                    && adopt.effectId().equals(admittedAdoptEffect.get()), "Original Effect facts or adoption identity changed");
            require(replayed.equals(waitFact(run)), "Worker recovery changed the committed Wait decision");
            LedgerFact after = ledgerFact(run); requireReceipt(after, receipt);
            require(after.dispatchCount() == 1 && after.adoptEffectId().equals(adopt.effectId()),
                    "Recovery repeated business acceptance or changed the adopting Effect");
            Map<String, Long> journal = facts.journal(run);
            require(journal.getOrDefault("EFFECT_LEASE_EXPIRED_UNKNOWN", 0L) == 0
                    && journal.getOrDefault("EFFECT_REDISPATCH_SCHEDULED", 0L) == 0
                    && journal.getOrDefault("WAIT_COMPLETED", 0L) == (afterNative ? 1 : 0)
                    && journal.getOrDefault("WAIT_TIMED_OUT", 0L) == (afterNative ? 0 : 1),
                    "Callback recovery produced another native decision or an unrelated Effect uncertainty");
            report = common(prepared, replayed, after);
            report.put("wait_before_workers", before); report.put("business_before_workers", retained);
            report.put("replay_db_time", replayAt); report.put("replay_native_calls", nativeCalls.get());
            report.put("replay_error", rejectedByTimeout ? "INVALID_WAIT_TOKEN" : null);
            report.put("application_rejections", List.of("wrong_run", "conflicting_receipt"));
            report.put("native_calls_during_application_rejections", 0);
            report.put("prepare_effect", prepareAfter); report.put("adopt_effect", adopt);
            report.put("prepare_action_entries", prepareEntries.get()); report.put("adopt_action_entries", adoptEntries.get());
            report.put("outcome", Map.of("operationId", adopted.operationId(), "requestDigest", adopted.requestDigest(),
                    "waitOutcome", adopted.waitOutcome().name(), "receiptDigest", adopted.receiptDigest(), "result", adopted.result()));
            report.put("journal", journal);
        }
        return report;
    }

    private DurableProcessEngine engine(OperationActions actions) {
        return AsyncOperationMain.engine(ledger, actions, new PostgresDurableStore(source));
    }
    private static DurableProcessEngine proxy(DurableProcessEngine delegate, Completion completion) {
        return (DurableProcessEngine) Proxy.newProxyInstance(DurableProcessEngine.class.getClassLoader(),
                new Class<?>[] {DurableProcessEngine.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("completeWait")) return completion.apply(arguments);
                    try { return method.invoke(delegate, arguments); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
    }
    private static void requireCall(Object[] arguments, String run, Receipt receipt) {
        require(arguments.length == 3 && arguments[0] instanceof ProcessRunId id && id.value().equals(run)
                && arguments[1] instanceof WaitToken
                && arguments[2].equals(Map.of("receiptDigest", receipt.receiptDigest())),
                "Callback lost the expected Run or the exact original completion payload");
    }
    private String originalRun() throws SQLException { return scenarioRun(source, batch + "/" + scenario); }
    private Prepared prepared(String run) { return ledger.snapshotByRun(run).orElseThrow().prepared(); }
    private Receipt expectedReceipt(Prepared prepared) { return Receipt.of(prepared, "callback-result:" + scenario); }
    private Map<String, Object> common(Prepared prepared, NativeWait wait, LedgerFact business) {
        require(prepared.request().deadline().equals(wait.dueAt()) && business.dispatchCount() == 1,
                "Original deadline or first business acceptance changed");
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("run_id", prepared.request().runId()); report.put("prepared", prepared);
        report.put("request_digest", prepared.request().requestDigest()); report.put("wait", wait); report.put("business", business);
        return report;
    }
    private static void requirePrepared(NativeEffect prepare) {
        require(prepare.status().equals("COMPLETED") && prepare.dispatchAttempts() == 1 && prepare.resultDigest() != null,
                "Setup did not retain the original completed prepare Effect");
    }
    private static void requireReceipt(LedgerFact fact, Receipt receipt) {
        require(fact.operationId().equals(receipt.operationId()) && fact.requestDigest().equals(receipt.requestDigest())
                && receipt.receiptDigest().equals(fact.receiptDigest()) && receipt.result().equals(fact.receiptResult()),
                "Original retained business receipt changed");
    }
    private static void requireActive(NativeWait wait) {
        require(wait.status().equals("ACTIVE") && wait.resolution() == null && wait.resolvedAt() == null
                && wait.resultEnvelopeBase64() == null, "Native Wait was already decided before completion");
    }
    private static void requireCompleted(NativeWait wait) {
        require(wait.status().equals("RESOLVED") && "COMPLETED".equals(wait.resolution())
                && wait.resolvedAt().isBefore(wait.dueAt()) && wait.resultEnvelopeBase64() != null,
                "Real native completion was not durably retained with a pre-deadline authority time");
    }
    private static void requireTimedOut(NativeWait wait) {
        require(wait.status().equals("RESOLVED") && "TIMED_OUT".equals(wait.resolution())
                && !wait.resolvedAt().isBefore(wait.dueAt())
                && Arrays.equals(Base64.getDecoder().decode(wait.resultPayloadBase64()), "{}".getBytes(StandardCharsets.UTF_8)),
                "Late original completion did not commit a payload-free native timeout");
    }
    private static void requireSameIdentity(NativeWait a, NativeWait b) {
        require(a.waitId().equals(b.waitId()) && a.tokenDigest().equals(b.tokenDigest()) && a.eventId().equals(b.eventId())
                && a.dueAt().equals(b.dueAt()), "Original Wait, capability, notification, or deadline changed");
    }
    private NativeWait waitFact(String run) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement("""
                SELECT w.wait_id,w.token_digest,o.event_id,w.status,w.resolution_kind,w.due_at,w.resolved_at,w.result_envelope
                  FROM public.cf_durable_wait w JOIN public.cf_durable_outbox o
                    ON o.run_id=w.run_id AND o.occurrence_id=w.wait_id AND o.event_type='WAIT_COMMITTED'
                 WHERE w.run_id=?::uuid AND w.kind='EXTERNAL'
                """)) {
            query.setQueryTimeout(10); query.setString(1, run);
            try (ResultSet rows = query.executeQuery()) {
                require(rows.next(), "Original external Wait or notification is absent");
                byte[] stored = rows.getBytes(8);
                NativeWait result = new NativeWait(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getString(5), instant(rows, 6), instant(rows, 7), stored == null ? null : base64(stored),
                        stored == null ? null : sha(stored), stored == null ? null : base64(Envelope.fromStoredBytes(stored).payload()));
                require(!rows.next(), "Another Wait or notification replaced the original occurrence"); return result;
            }
        }
    }
    private LedgerFact ledgerFact(String run) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement("""
                SELECT operation_id,request_digest,dispatch_count,receipt_digest,receipt_result,adopt_effect_id,
                       row_to_json(o)::text FROM async_example.operation o WHERE run_id=?::uuid
                """)) {
            query.setQueryTimeout(10); query.setString(1, run);
            try (ResultSet rows = query.executeQuery()) {
                require(rows.next(), "Original business ledger is absent");
                LedgerFact result = new LedgerFact(rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4),
                        rows.getString(5), rows.getString(6), sha(rows.getString(7).getBytes(StandardCharsets.UTF_8)));
                require(!rows.next(), "Another business operation replaced the original Run"); return result;
            }
        }
    }
    private long effectCount(String run, String element) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(
                "SELECT count(*) FROM public.cf_durable_effect WHERE run_id=?::uuid AND element_id=?")) {
            query.setQueryTimeout(10); query.setString(1, run); query.setString(2, element);
            try (ResultSet rows = query.executeQuery()) { require(rows.next(), "Missing effect count"); return rows.getLong(1); }
        }
    }
    private static Instant instant(ResultSet rows, int column) throws SQLException {
        OffsetDateTime value = rows.getObject(column, OffsetDateTime.class); return value == null ? null : value.toInstant();
    }
    private static String base64(byte[] bytes) { return Base64.getEncoder().encodeToString(bytes); }
    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing required setting: " + name);
        return value;
    }
    @FunctionalInterface private interface Completion { Object apply(Object[] arguments) throws Exception; }
    private static final class SimulatedCallbackResponseFailure extends RuntimeException {
        private final String point;
        private SimulatedCallbackResponseFailure(String point) { super("Controlled callback response failure: " + point); this.point = point; }
    }
    record NativeWait(String waitId, String tokenDigest, String eventId, String status, String resolution,
                      Instant dueAt, Instant resolvedAt, String resultEnvelopeBase64, String resultEnvelopeSha256,
                      String resultPayloadBase64) {}
    record LedgerFact(String operationId, String requestDigest, int dispatchCount, String receiptDigest,
                      String receiptResult, String adoptEffectId, String rowSha256) {}
}
