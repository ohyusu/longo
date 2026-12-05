package example;

import com.alibaba.compileflow.common.extension.ExtensionResources;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.error.DurableProcessException;
import com.alibaba.compileflow.durable.api.error.DurableErrorCode;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunResult;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessModelType;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import example.OperationProtocol.*;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

/** Independent artifact consumer. Every phase is launched in a different JVM by verify.py. */
public final class AsyncOperationMain {
    static final ProcessDefinition DEFINITION = ProcessDefinition.classpath(ProcessModelType.TBBPM,
            OperationExtensions.PROCESS_CODE, "flows/async-business-operation.tbbpm.xml");
    private static final String IMPLEMENTATION = OperationProtocol.hash("example-local-business-ledger/v1");

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Usage: <migrate|prepare|resume|boundary> <batch UUID>");
        String phase = args[0];
        String batch = UUID.fromString(args[1]).toString();
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(required("ASYNC_EXAMPLE_JDBC_URL"));
        source.setUser(required("ASYNC_EXAMPLE_JDBC_USER"));
        source.setPassword(System.getenv().getOrDefault("ASYNC_EXAMPLE_JDBC_PASSWORD", ""));
        source.setConnectTimeout(5);
        source.setSocketTimeout(10);
        byte[] keyBytes = Base64.getDecoder().decode(required("ASYNC_EXAMPLE_KEY_BASE64"));
        OperationStore ledger = new OperationStore(source, new SecretKeySpec(keyBytes, "AES"));
        switch (phase) {
            case "migrate" -> {
                Flyway.configure().dataSource(source).locations("classpath:db/compileflow-durable/postgres/migration")
                        .load().migrate();
                Flyway.configure().dataSource(source).defaultSchema("async_example").schemas("async_example")
                        .locations("classpath:db/async-example").load().migrate();
                verifyTextProtocol();
                verifyConcurrentPreparation(ledger);
                evidence(phase, List.of("real_postgresql_migrations", "unicode_identity_exact",
                        "malformed_unicode_and_nul_rejected_before_dispatch",
                        "infrastructure_failure_not_counted_as_rejection", "concurrent_prepare_single_original_winner"));
            }
            case "prepare" -> prepare(source, ledger, batch);
            case "resume" -> resume(source, ledger, batch);
            case "boundary" -> boundary(source, ledger, batch);
            default -> throw new IllegalArgumentException("Unknown phase");
        }
    }

    private static void prepare(DataSource source, OperationStore ledger, String batch) throws Exception {
        System.setProperty("async.example.loseFirstDeliveryAck", "true");
        long windowSeconds = Long.parseLong(System.getenv().getOrDefault("ASYNC_EXAMPLE_DEADLINE_SECONDS", "60"));
        if (windowSeconds < 20 || windowSeconds > 180) throw new IllegalArgumentException("Deadline window must be 20..180 seconds");
        Instant deadline = ledger.now().plusSeconds(windowSeconds).truncatedTo(ChronoUnit.MILLIS);
        Request completed = request(deadline, "completed");
        Request expired = request(deadline, "expired");
        Request receiptGap = request(deadline, "receipt-gap");
        remember(source, batch + "/completed", completed);
        remember(source, batch + "/expired", expired);
        remember(source, batch + "/receipt-gap", receiptGap);
        try (DurableProcessEngine engine = engine(source, ledger)) {
            engine.start(new ProcessRunId(completed.runId()), DEFINITION, Map.of("request", completed));
            engine.start(new ProcessRunId(expired.runId()), DEFINITION, Map.of("request", expired));
            engine.start(new ProcessRunId(receiptGap.runId()), DEFINITION, Map.of("request", receiptGap));
            engine.startWorkers();
            await(Duration.ofSeconds(40), () -> acceptedTwice(ledger, completed.runId())
                    && acceptedTwice(ledger, expired.runId()) && acceptedTwice(ledger, receiptGap.runId()),
                    "Native Wait delivery and replay were not observed before the bound");
            check(engine.getRun(new ProcessRunId(completed.runId())).orElseThrow().status() == ProcessRunStatus.WAITING,
                    "Accepted business work must remain a native WAITING Run");
            check(engine.getRun(new ProcessRunId(expired.runId())).orElseThrow().status() == ProcessRunStatus.WAITING,
                    "Pending business work must not become an unknown Effect");
            engine.stopWorkersAsync().toCompletableFuture().get(45, TimeUnit.SECONDS);
            check(ledger.now().isBefore(deadline), "Evidence window elapsed before the on-time callback");

            Prepared prepared = ledger.snapshotByRun(completed.runId()).orElseThrow().prepared();
            Receipt receipt = Receipt.of(prepared, "business-result:original");
            ledger.complete(engine, completed.runId(), receipt);
            ledger.complete(engine, completed.runId(), receipt);
            reject(() -> ledger.complete(engine, expired.runId(), receipt), "Wrong-Run callback was accepted");
            reject(() -> ledger.complete(engine, completed.runId(),
                    Receipt.of(prepared.operationId(), "0".repeat(64), receipt.result())), "Wrong-request callback was accepted");
            reject(() -> ledger.complete(engine, completed.runId(), Receipt.of(prepared, "business-result:conflict")),
                    "Conflicting duplicate callback was accepted");
            reject(() -> ledger.complete(engine, completed.runId(),
                    Receipt.of("0".repeat(64), prepared.request().requestDigest(), receipt.result())),
                    "Unknown-operation callback was accepted");
            rejectMissingInvocation(() -> new OperationActions(ledger).prepare(completed, UUID.randomUUID().toString()),
                    "Preparation accepted a fabricated invocation outside CF");

            Prepared gap = ledger.snapshotByRun(receiptGap.runId()).orElseThrow().prepared();
            ledger.retainReceipt(receiptGap.runId(), Receipt.of(gap, "business-result:receipt-before-native-ack"));
            assertNativeWaitActive(source, receiptGap.runId());
            check(ledger.snapshotByRun(receiptGap.runId()).orElseThrow().receiptDigest().isPresent(),
                    "Business receipt was not retained before the simulated callback crash");
            assertNativeWait(source, completed.runId(), WaitOutcome.COMPLETED);
            check(ledger.snapshotByRun(completed.runId()).orElseThrow().adopted().isEmpty(),
                    "The completed result must not be adopted until the next native Effect");
        }
        evidence("prepare", List.of("wait_committed_before_dispatch", "pending_is_native_waiting",
                "native_outbox_response_loss_replayed_once", "same_callback_idempotent", "wrong_run_rejected",
                "wrong_request_rejected", "conflicting_callback_rejected", "unknown_operation_rejected",
                "fabricated_effect_rejected", "completion_committed_before_deadline", "adoption_not_executed_early",
                "receipt_retained_before_native_completion"));
    }

    private static void resume(DataSource source, OperationStore ledger, String batch) throws Exception {
        String completedRun = scenarioRun(source, batch + "/completed");
        String expiredRun = scenarioRun(source, batch + "/expired");
        String receiptGapRun = scenarioRun(source, batch + "/receipt-gap");
        Prepared completed = ledger.snapshotByRun(completedRun).orElseThrow().prepared();
        Prepared expired = ledger.snapshotByRun(expiredRun).orElseThrow().prepared();
        Prepared receiptGap = ledger.snapshotByRun(receiptGapRun).orElseThrow().prepared();
        // Observe the database authority clock; a wall-clock sleep is never evidence that a deadline passed.
        await(Duration.ofSeconds(190), () -> !ledger.now().isBefore(completed.request().deadline()),
                "Database authority clock did not reach the frozen deadline");
        try (DurableProcessEngine engine = engine(source, ledger)) {
            // This is the original completed Wait, now replayed after its deadline in a fresh JVM.
            Receipt receipt = Receipt.of(completed, "business-result:original");
            ledger.complete(engine, completedRun, receipt);
            Receipt lateReceipt = Receipt.of(expired, "business-result:late");
            boolean timedOut = false;
            try {
                ledger.complete(engine, expiredRun, lateReceipt);
            } catch (DurableProcessException expected) {
                check(expected.getErrorCode() == DurableErrorCode.INVALID_WAIT_TOKEN, "Unexpected native late-completion error");
                timedOut = true;
            }
            check(timedOut, "Late callback must not complete the native Wait");
            Receipt retainedBeforeAck = Receipt.of(receiptGap, "business-result:receipt-before-native-ack");
            boolean gapTimedOut = false;
            try { ledger.complete(engine, receiptGapRun, retainedBeforeAck); }
            catch (DurableProcessException expected) {
                check(expected.getErrorCode() == DurableErrorCode.INVALID_WAIT_TOKEN, "Unexpected recovered-callback error");
                gapTimedOut = true;
            }
            check(gapTimedOut, "A receipt alone must not promote the original timed-out Wait");
            assertNativeWait(source, receiptGapRun, WaitOutcome.TIMED_OUT);
            assertNativeWait(source, completedRun, WaitOutcome.COMPLETED);
            assertNativeWait(source, expiredRun, WaitOutcome.TIMED_OUT);
            engine.startWorkers();
            await(Duration.ofSeconds(45), () -> succeeded(engine, completedRun)
                    && succeeded(engine, expiredRun) && succeeded(engine, receiptGapRun),
                    "Native adoption did not reach terminal Process results");

            Outcome adopted = outcome(engine, completedRun);
            check(adopted.waitOutcome() == WaitOutcome.COMPLETED && adopted.result().equals(receipt.result())
                    && adopted.receiptDigest().equals(receipt.receiptDigest())
                    && adopted.operationId().equals(completed.operationId())
                    && adopted.requestDigest().equals(completed.request().requestDigest()),
                    "Late recovery changed or misbound the original accepted result");
            String adoptionEffect = originalAdoptionEffect(source, completedRun);
            check(ledger.adopt(completed, WaitOutcome.COMPLETED, receipt.receiptDigest(), adoptionEffect).equals(adopted),
                    "Exact ledger adoption replay changed the retained result");
            reject(() -> ledger.adopt(completed, WaitOutcome.TIMED_OUT, null, adoptionEffect),
                    "Ledger adoption replay accepted a different Wait outcome");
            reject(() -> ledger.adopt(completed, WaitOutcome.COMPLETED, "0".repeat(64), adoptionEffect),
                    "Ledger adoption replay accepted a different receipt");
            reject(() -> ledger.adopt(completed, WaitOutcome.COMPLETED, receipt.receiptDigest(), UUID.randomUUID().toString()),
                    "Ledger adoption replay accepted another Effect identity");
            Outcome timeout = outcome(engine, expiredRun);
            check(timeout.waitOutcome() == WaitOutcome.TIMED_OUT && timeout.result().isEmpty()
                    && timeout.receiptDigest().isEmpty(), "A late external result was adopted after native timeout");
            OperationStore.Snapshot late = ledger.snapshotByRun(expiredRun).orElseThrow();
            check(late.receiptDigest().orElseThrow().equals(lateReceipt.receiptDigest()),
                    "Late external fact must remain inspectable independently of adoption");
            check(outcome(engine, receiptGapRun).waitOutcome() == WaitOutcome.TIMED_OUT
                    && outcome(engine, receiptGapRun).result().isEmpty(),
                    "Recovered callback promoted a receipt that never completed its original Wait");
            check(ledger.snapshotByRun(receiptGapRun).orElseThrow().receiptDigest().orElseThrow()
                    .equals(retainedBeforeAck.receiptDigest()), "Recovered callback replaced the original receipt");
            for (String run : List.of(completedRun, expiredRun, receiptGapRun)) {
                OperationStore.Snapshot snapshot = ledger.snapshotByRun(run).orElseThrow();
                check(snapshot.dispatchCount() == 1, "Restart dispatched business work again");
                check(snapshot.adopted().orElseThrow().equals(outcome(engine, run)), "Persisted adoption disagrees with CF output");
            }
        }
        evidence("resume", List.of("fresh_jvm_recovered_original_run", "completed_callback_replay_after_deadline",
                "late_completion_committed_timed_out", "late_recovery_adopts_original_receipt",
                "late_business_fact_retained_without_adoption", "restart_does_not_redispatch",
                "exact_run_request_operation_result_binding", "native_process_output_matches_retained_adoption",
                "receipt_without_native_ack_cannot_promote_timeout", "ledger_adoption_replay_identity_verified"));
    }

    private static void boundary(DataSource source, OperationStore ledger, String batch) throws Exception {
        Instant due = ledger.now().truncatedTo(ChronoUnit.MILLIS);
        Request alreadyDue = request(due, "deadline-boundary");
        remember(source, batch + "/boundary", alreadyDue);
        try (DurableProcessEngine engine = engine(source, ledger)) {
            engine.start(new ProcessRunId(alreadyDue.runId()), DEFINITION, Map.of("request", alreadyDue));
            engine.startWorkers();
            await(Duration.ofSeconds(45), () -> succeeded(engine, alreadyDue.runId()), "Already-due native Wait did not finish");
            OperationStore.Snapshot snapshot = ledger.snapshotByRun(alreadyDue.runId()).orElseThrow();
            check(snapshot.dispatchCount() == 0 && snapshot.deliveryAttempts() == 0,
                    "Already-due Wait dispatched business work");
            check(snapshot.prepared().request().deadline().equals(due), "Frozen deadline was extended");
            check(outcome(engine, alreadyDue.runId()).waitOutcome() == WaitOutcome.TIMED_OUT,
                    "Already-due Wait did not preserve native timeout");
        }
        System.setProperty("async.example.delayDeliveryUntilDeadline", "true");
        Request delayed = request(ledger.now().plusSeconds(20).truncatedTo(ChronoUnit.MILLIS), "deferred-delivery");
        remember(source, batch + "/delayed-delivery", delayed);
        try (DurableProcessEngine engine = engine(source, ledger)) {
            engine.start(new ProcessRunId(delayed.runId()), DEFINITION, Map.of("request", delayed));
            engine.startWorkers();
            await(Duration.ofSeconds(45), () -> succeeded(engine, delayed.runId())
                    && ledger.snapshotByRun(delayed.runId()).orElseThrow().deliveryAttempts() >= 1,
                    "The original committed notification did not reach its delayed destination");
            OperationStore.Snapshot snapshot = ledger.snapshotByRun(delayed.runId()).orElseThrow();
            check(snapshot.dispatchCount() == 0, "First delivery after deadline dispatched new business work");
            check(outcome(engine, delayed.runId()).waitOutcome() == WaitOutcome.TIMED_OUT,
                    "Late notification changed the committed timeout");
            assertNativeWait(source, delayed.runId(), WaitOutcome.TIMED_OUT);
        }
        evidence("boundary", List.of("already_due_wait_times_out_without_dispatch", "deadline_never_regenerated",
                "first_notification_after_deadline_cannot_dispatch", "late_notification_preserves_native_timeout"));
    }

    private static void verifyTextProtocol() {
        boolean infrastructureFailurePropagated = false;
        try {
            reject(() -> { throw new IllegalStateException("Business ledger operation failed",
                    new SQLException("Synthetic infrastructure outage")); }, "Expected a domain rejection");
        } catch (IllegalStateException infrastructureFailure) {
            infrastructureFailurePropagated = infrastructureFailure.getCause() instanceof SQLException;
        }
        check(infrastructureFailurePropagated, "Infrastructure failure was counted as a successful identity rejection");
        check(!OperationProtocol.hash("?").equals(OperationProtocol.hash("é")), "Distinct Unicode text shared an encoding");
        check(!OperationProtocol.hash("é").equals(OperationProtocol.hash("e" + (char) 0x0301)),
                "Protocol silently normalized distinct Unicode sequences");
        String invalid = String.valueOf((char) 0xD800);
        reject(() -> OperationProtocol.hash(invalid), "Digest encoder silently replaced an isolated surrogate");
        Request original = request(Instant.parse("2030-01-01T00:00:00Z"), "unicode");
        reject(() -> new Request(original.runId(), original.toolCallId(), original.toolName(), invalid,
                original.implementationDigest(), original.deadline()), "Request accepted malformed Unicode");
        reject(() -> new Request(original.runId(), original.toolCallId(), original.toolName(), "a" + (char) 0 + "b",
                original.implementationDigest(), original.deadline()), "Request accepted PostgreSQL-incompatible NUL");
        Prepared prepared = Prepared.of(original, UUID.randomUUID().toString());
        reject(() -> Receipt.of(prepared, String.valueOf((char) 0xDC00)), "Receipt accepted malformed Unicode");
    }

    /** A real two-connection ledger race; this is separate from native Effect invocation evidence. */
    private static void verifyConcurrentPreparation(OperationStore ledger) throws Exception {
        Request firstRequest = request(ledger.now().plusSeconds(180).truncatedTo(ChronoUnit.MILLIS), "concurrent-prepare");
        Request secondRequest = new Request(firstRequest.runId(), firstRequest.toolCallId(), firstRequest.toolName(),
                firstRequest.input() + ":conflict", firstRequest.implementationDigest(), firstRequest.deadline());
        Prepared first = Prepared.of(firstRequest, UUID.randomUUID().toString());
        Prepared second = Prepared.of(secondRequest, UUID.randomUUID().toString());
        CyclicBarrier start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        List<Prepared> accepted = new ArrayList<>();
        int rejected = 0;
        try {
            List<Future<Prepared>> attempts = new ArrayList<>();
            for (Prepared prepared : List.of(first, second)) attempts.add(workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return ledger.prepare(prepared);
            }));
            for (Future<Prepared> attempt : attempts) {
                try { accepted.add(attempt.get(30, TimeUnit.SECONDS)); }
                catch (ExecutionException failure) {
                    if (failure.getCause() instanceof IllegalArgumentException) rejected++;
                    else throw new AssertionError("Infrastructure failure is not a preparation identity rejection", failure);
                }
            }
        } finally {
            workers.shutdownNow();
            check(workers.awaitTermination(10, TimeUnit.SECONDS), "Concurrent preparation workers did not terminate");
        }
        check(accepted.size() == 1 && rejected == 1, "Concurrent preparation did not retain exactly one original winner");
        OperationStore.Snapshot snapshot = ledger.snapshotByRun(firstRequest.runId()).orElseThrow();
        Prepared winner = accepted.get(0);
        Prepared loser = winner.equals(first) ? second : first;
        check(snapshot.prepared().equals(winner) && snapshot.dispatchCount() == 0 && snapshot.deliveryAttempts() == 0
                && snapshot.receiptDigest().isEmpty() && snapshot.adopted().isEmpty(),
                "Conflicting preparation changed the winner or executed business work");
        check(ledger.prepare(winner).equals(winner), "Concurrent winner did not replay exactly");
        reject(() -> ledger.prepare(loser), "Conflicting preparation changed the already committed winner");
        check(ledger.snapshotByRun(firstRequest.runId()).orElseThrow().equals(snapshot),
                "Rejected preparation changed original dispatch, receipt, or adoption facts");
    }

    /** This checks business-ledger replay, not a simulated native Effect ACK-loss window. */
    private static String originalAdoptionEffect(DataSource source, String runId) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(
                "SELECT adopt_effect_id FROM async_example.operation WHERE run_id=?::uuid")) {
            query.setQueryTimeout(10); query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                check(rows.next(), "Original adoption is absent");
                String result = rows.getString(1);
                check(result != null, "Original adoption Effect is absent");
                return result;
            }
        }
    }

    private static DurableProcessEngine engine(DataSource source, OperationStore ledger) {
        return engine(ledger, new OperationActions(ledger), new PostgresDurableStore(source));
    }

    static DurableProcessEngine engine(OperationStore ledger, OperationActions actions, DurableStore provider) {
        var config = DurableProcessEngineConfig.builder(provider)
                .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                .extensionResources(ExtensionResources.builder().bind(OperationStore.class, ledger).build())
                .worker(new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(30),
                        Duration.ofMillis(25), Duration.ofMillis(100), 10000, 8, 1, 2, 1))
                .outbox(new DurableProcessEngineConfig.Outbox(1, Duration.ofMillis(25), Duration.ofMillis(100), 10))
                .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(100), 100))
                .build();
        return DurableProcessEngineFactory.create(config, new ProcessComponentResolver() {
            @Override public <T> T resolve(String name, Class<T> type) {
                if (!"operationActions".equals(name)) return ProcessComponentResolver.disabled().resolve(name, type);
                return type.cast(actions);
            }
        });
    }
    static Request request(Instant due, String call) {
        return new Request(UUID.randomUUID().toString(), call, "example.publish", "immutable-command:" + call,
                IMPLEMENTATION, due);
    }
    private static boolean acceptedTwice(OperationStore ledger, String runId) {
        return ledger.snapshotByRun(runId).filter(value -> value.dispatchCount() == 1
                && value.deliveryAttempts() >= 2 && value.adopted().isEmpty()).isPresent();
    }
    static boolean succeeded(DurableProcessEngine engine, String runId) {
        ProcessRunStatus status = engine.getRun(new ProcessRunId(runId)).orElseThrow().status();
        if (status.isTerminal() && status != ProcessRunStatus.SUCCEEDED)
            throw new AssertionError("Native Process terminated unexpectedly: " + status);
        return status == ProcessRunStatus.SUCCEEDED;
    }
    static Outcome outcome(DurableProcessEngine engine, String runId) {
        ProcessRunResult result = engine.getRunResult(new ProcessRunId(runId));
        check(result instanceof ProcessRunResult.Succeeded, "Native Process did not succeed");
        Object outcome = ((ProcessRunResult.Succeeded) result).output().get("outcome");
        check(outcome instanceof Outcome, "Native output did not preserve its declared record type");
        return (Outcome) outcome;
    }
    static void remember(DataSource source, String label, Request request) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO async_example.scenario(label,run_id,deadline) VALUES (?,?::uuid,?)")) {
            insert.setQueryTimeout(10);
            insert.setString(1, label); insert.setString(2, request.runId()); insert.setTimestamp(3, Timestamp.from(request.deadline()));
            insert.executeUpdate();
        }
    }
    static String scenarioRun(DataSource source, String label) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(
                "SELECT run_id FROM async_example.scenario WHERE label=?")) {
            query.setQueryTimeout(10); query.setString(1, label);
            try (ResultSet rows = query.executeQuery()) {
                check(rows.next(), "Original scenario is absent; resume cannot create another Run");
                return rows.getString(1);
            }
        }
    }
    private static void assertNativeWaitActive(DataSource source, String runId) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(
                "SELECT status,resolution_kind FROM public.cf_durable_wait WHERE run_id=?::uuid AND kind='EXTERNAL'")) {
            query.setQueryTimeout(10); query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                check(rows.next() && "ACTIVE".equals(rows.getString(1)) && rows.getString(2) == null && !rows.next(),
                        "Receipt-only scenario unexpectedly completed or lost the original Wait");
            }
        }
    }
    /** Read-only evidence of the real Store decision; the example never updates CF tables. */
    static void assertNativeWait(DataSource source, String runId, WaitOutcome expected) throws SQLException {
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(
                "SELECT resolution_kind,resolved_at,due_at FROM public.cf_durable_wait WHERE run_id=?::uuid AND kind='EXTERNAL'")) {
            query.setQueryTimeout(10); query.setString(1, runId);
            try (ResultSet rows = query.executeQuery()) {
                check(rows.next(), "Real native Wait fact is absent");
                check(expected.name().equals(rows.getString(1)), "Native committed Wait outcome differs");
                Instant resolved = rows.getTimestamp(2).toInstant();
                Instant due = rows.getTimestamp(3).toInstant();
                check((expected == WaitOutcome.COMPLETED) == resolved.isBefore(due),
                        "Native decision disagrees with the frozen database deadline");
                check(!rows.next(), "Unexpected second external Wait");
            }
        }
    }
    static void await(Duration maximum, BooleanSupplier condition, String failure) throws InterruptedException {
        long bound = System.nanoTime() + maximum.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= bound) throw new AssertionError(failure);
            Thread.sleep(20);
        }
    }
    static void reject(Runnable operation, String failure) {
        boolean rejected = false;
        try { operation.run(); } catch (IllegalArgumentException expected) { rejected = true; }
        check(rejected, failure);
    }
    private static void rejectMissingInvocation(Runnable operation, String failure) {
        boolean rejected = false;
        try { operation.run(); }
        catch (IllegalStateException expected) {
            check("A real admitted native Effect invocation is required".equals(expected.getMessage()),
                    "Unexpected failure must not count as rejection of a fabricated invocation");
            rejected = true;
        }
        check(rejected, failure);
    }
    private static void check(boolean value, String failure) { if (!value) throw new AssertionError(failure); }
    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing required setting: " + key);
        return value;
    }
    private static void evidence(String phase, List<String> checks) {
        String names = checks.stream().map(value -> "\"" + value + "\"").collect(java.util.stream.Collectors.joining(","));
        System.out.println("ASYNC_EVIDENCE {\"phase\":\"" + phase + "\",\"passed\":true,\"checks\":[" + names
                + "],\"real_postgresql\":true,\"external_service\":\"local_durable_business_fixture\"}");
    }
}
