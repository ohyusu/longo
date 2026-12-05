package example;

import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.api.validation.DurableScheduleTime;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import example.OperationProtocol.*;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import static example.AsyncOperationMain.*;
import static example.EffectCrashEvidence.require;

/** Narrow deadline regression gate. Existing 53-check verification is deliberately unchanged. */
public final class DeadlineContractGate {
    private static final Duration BOUND = Duration.ofSeconds(45);

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Usage: <contract|native> <batch UUID>");
        String batch = UUID.fromString(args[1]).toString();
        switch (args[0]) {
            case "contract" -> contract(batch);
            case "native" -> nativeGate(batch);
            default -> throw new IllegalArgumentException("Unknown deadline gate phase");
        }
    }

    private static void contract(String batch) throws Exception {
        List<Map<String, Object>> valid = new ArrayList<>();
        for (Vector vector : List.of(new Vector("minimum", DurableScheduleTime.MINIMUM),
                new Vector("maximum", DurableScheduleTime.MAXIMUM), new Vector("epoch", Instant.EPOCH))) {
            Request request = request(batch, vector.name(), vector.deadline());
            require(request.deadline() == vector.deadline(), "Legal deadline was replaced or normalized");
            valid.add(identity(vector.name(), request));
        }
        List<Map<String, Object>> invalid = new ArrayList<>();
        boolean passed = true;
        for (Vector vector : List.of(new Vector("lower_minus_ms", DurableScheduleTime.MINIMUM.minusMillis(1)),
                new Vector("upper_plus_ms", DurableScheduleTime.MAXIMUM.plusMillis(1)),
                new Vector("sub_millisecond", Instant.EPOCH.plusNanos(1)), new Vector("null", null),
                new Vector("instant_min", Instant.MIN), new Vector("instant_max", Instant.MAX))) {
            String rejection = "accepted";
            boolean domainRejection = false;
            try { request(batch, vector.name(), vector.deadline()); }
            catch (IllegalArgumentException expected) {
                rejection = expected.getClass().getName();
                domainRejection = expected instanceof DurableScheduleTime.InvalidValueException;
            }
            passed &= domainRejection;
            invalid.add(Map.of("name", vector.name(), "classification", rejection,
                    "public_validator_rejection", domainRejection));
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("phase", "contract"); report.put("passed", passed); report.put("batch", batch);
        report.put("valid", valid); report.put("invalid", invalid);
        emit(report);
        require(passed, "Request accepted an invalid native Wait deadline or bypassed the public validator");
    }

    private static void nativeGate(String batch) throws Exception {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(required("ASYNC_EXAMPLE_JDBC_URL")); source.setUser(required("ASYNC_EXAMPLE_JDBC_USER"));
        source.setPassword(System.getenv().getOrDefault("ASYNC_EXAMPLE_JDBC_PASSWORD", ""));
        source.setConnectTimeout(5); source.setSocketTimeout(10);
        Flyway.configure().dataSource(source).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        Flyway.configure().dataSource(source).defaultSchema("async_example").schemas("async_example")
                .locations("classpath:db/async-example").load().migrate();
        OperationStore ledger = new OperationStore(source,
                new SecretKeySpec(Base64.getDecoder().decode(required("ASYNC_EXAMPLE_KEY_BASE64")), "AES"));
        EffectCrashEvidence facts = new EffectCrashEvidence(source);
        List<Map<String, Object>> positive = new ArrayList<>();
        try (DurableProcessEngine engine = AsyncOperationMain.engine(ledger, new OperationActions(ledger),
                new PostgresDurableStore(source))) {
            Request minimum = request(batch, "minimum", DurableScheduleTime.MINIMUM);
            engine.start(new ProcessRunId(minimum.runId()), DEFINITION, Map.of("request", minimum));
            engine.startWorkers();
            await(BOUND, () -> succeeded(engine, minimum.runId()), "Native MINIMUM did not complete within the bound");
            OperationStore.Snapshot min = ledger.snapshotByRun(minimum.runId()).orElseThrow();
            require(min.dispatchCount() == 0 && min.deliveryAttempts() == 0
                    && outcome(engine, minimum.runId()).waitOutcome() == WaitOutcome.TIMED_OUT,
                    "Legal MINIMUM did not time out without first business acceptance");
            positive.add(nativeIdentity("minimum", minimum, min, facts, source));

            Request maximum = request(batch, "maximum", DurableScheduleTime.MAXIMUM);
            engine.start(new ProcessRunId(maximum.runId()), DEFINITION, Map.of("request", maximum));
            await(BOUND, () -> ledger.snapshotByRun(maximum.runId()).filter(value -> value.dispatchCount() == 1).isPresent()
                    && engine.getRun(new ProcessRunId(maximum.runId())).orElseThrow().status() == ProcessRunStatus.WAITING,
                    "Native MAXIMUM did not reach its real Wait and first business acceptance");
            Prepared maxPrepared = ledger.snapshotByRun(maximum.runId()).orElseThrow().prepared();
            Receipt receipt = Receipt.of(maxPrepared, "deadline-result:maximum");
            ledger.complete(engine, maximum.runId(), receipt);
            await(BOUND, () -> succeeded(engine, maximum.runId()), "Native MAXIMUM callback did not complete");
            OperationStore.Snapshot max = ledger.snapshotByRun(maximum.runId()).orElseThrow();
            Outcome adopted = outcome(engine, maximum.runId());
            require(max.dispatchCount() == 1 && adopted.waitOutcome() == WaitOutcome.COMPLETED
                    && adopted.receiptDigest().equals(receipt.receiptDigest()) && adopted.result().equals(receipt.result()),
                    "Legal MAXIMUM lost the original callback or repeated business acceptance");
            positive.add(nativeIdentity("maximum", maximum, max, facts, source));

            String invalidRun = runId(batch, "invalid_upper");
            boolean rejected = false;
            try {
                // Argument construction must reject before native admission or a business-ledger write.
                engine.start(new ProcessRunId(invalidRun), DEFINITION,
                        Map.of("request", request(batch, "invalid_upper", DurableScheduleTime.MAXIMUM.plusMillis(1))));
            } catch (DurableScheduleTime.InvalidValueException expected) {
                rejected = true;
            }
            if (rejected) {
                require(engine.getRun(new ProcessRunId(invalidRun)).isEmpty() && ledger.snapshotByRun(invalidRun).isEmpty(),
                        "Invalid deadline was rejected only after native admission or a business-ledger write");
                emit(Map.of("phase", "native", "batch", batch, "passed", true, "positive", positive,
                        "invalid_upper_rejected_before_admission", true, "invalid_run_id", invalidRun,
                        "invalid_native_run_absent", true, "invalid_ledger_absent", true));
                return;
            }

            throw new AssertionError("Invalid deadline was admitted");
        }
    }

    private static Map<String, Object> nativeIdentity(String name, Request request, OperationStore.Snapshot snapshot,
            EffectCrashEvidence facts, PGSimpleDataSource source) throws Exception {
        require(snapshot.prepared().request().equals(request), "Prepared request changed after database serialization");
        EffectCrashEvidence.WaitFact wait = facts.waitFact(request.runId()).orElseThrow();
        require(wait.dueAt().equals(request.deadline()), "Database changed the original deadline");
        Map<String, Object> result = new LinkedHashMap<>(identity(name, request));
        result.put("wait", wait); result.put("dispatch_count", snapshot.dispatchCount());
        result.put("prepare_effect", facts.effect(request.runId(), "prepare"));
        result.put("sql_deadline", exactSqlDeadline(source, request));
        return result;
    }

    private static Map<String, Object> exactSqlDeadline(PGSimpleDataSource source, Request request) throws Exception {
        // Epoch arithmetic is independent of JDBC calendar conversion; a wrong writer/reader cannot cancel out.
        try (Connection connection = source.getConnection()) {
            connection.setReadOnly(true);
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT o.deadline, extract(epoch FROM o.deadline), w.due_at, extract(epoch FROM w.due_at),
                           (o.deadline AT TIME ZONE 'UTC')::text, (w.due_at AT TIME ZONE 'UTC')::text
                      FROM async_example.operation o JOIN public.cf_durable_wait w ON w.run_id=o.run_id
                     WHERE o.run_id=?::uuid AND w.kind='EXTERNAL'
                    """)) {
                query.setQueryTimeout(10); query.setString(1, request.runId());
                try (ResultSet rows = query.executeQuery()) {
                    require(rows.next(), "Original deadline facts are absent");
                    Instant business = rows.getObject(1, OffsetDateTime.class).toInstant();
                    Instant nativeDeadline = rows.getObject(3, OffsetDateTime.class).toInstant();
                    BigDecimal expectedEpoch = BigDecimal.valueOf(request.deadline().toEpochMilli(), 3);
                    BigDecimal businessEpoch = rows.getBigDecimal(2), nativeEpoch = rows.getBigDecimal(4);
                    require(business.equals(request.deadline()) && nativeDeadline.equals(request.deadline())
                            && businessEpoch.compareTo(expectedEpoch) == 0 && nativeEpoch.compareTo(expectedEpoch) == 0,
                            "Persisted SQL epoch or typed UTC deadline differs from the original Request");
                    Map<String, Object> result = Map.of("business_utc", rows.getString(5), "native_utc", rows.getString(6),
                            "business_epoch_seconds", businessEpoch.toPlainString(),
                            "native_epoch_seconds", nativeEpoch.toPlainString(), "typed_utc", business.toString());
                    require(!rows.next(), "Duplicate native deadline occurrence");
                    return result;
                }
            }
        }
    }

    private static Map<String, Object> identity(String name, Request request) throws Exception {
        // These are the v1 digest-input bytes, distinct from the opaque native Effect envelope below.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            for (String value : List.of("async-operation-request/v1", request.runId(), request.toolCallId(),
                    request.toolName(), request.input(), request.implementationDigest(), request.deadline().toString())) {
                byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
                output.writeInt(encoded.length); output.write(encoded);
            }
        }
        require(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
                .equals(request.requestDigest()), "Request no longer uses its original v1 digest-input encoding");
        return Map.of("name", name, "run_id", request.runId(), "deadline", request.deadline().toString(),
                "request_digest", request.requestDigest(), "canonical_request_bytes", Base64.getEncoder().encodeToString(bytes.toByteArray()));
    }
    private static Request request(String batch, String name, Instant deadline) {
        return new Request(runId(batch, name), "deadline:" + name, "example.publish", "deadline-fixture:é e\u0301 🌿",
                OperationProtocol.hash("example-local-business-ledger/v1"), deadline);
    }
    private static String runId(String batch, String name) {
        return UUID.nameUUIDFromBytes(("deadline-gate/v1/" + batch + "/" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing required setting: " + name);
        return value;
    }
    private static void emit(Map<String, Object> report) {
        Map<String, Object> detached = new LinkedHashMap<>(report);
        detached.put("jvm_pid", ProcessHandle.current().pid());
        detached.put("runtime", Map.of("java.version", System.getProperty("java.version"),
                "os.arch", System.getProperty("os.arch"), "java.home", System.getProperty("java.home")));
        System.out.println("DEADLINE_EVIDENCE " + EffectCrashEvidence.json(detached));
    }
    private record Vector(String name, Instant deadline) {}
}
