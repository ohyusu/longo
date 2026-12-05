package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.SessionTarget;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Real process death at the existing admission transaction boundary; no production fault hooks. */
@EnabledIfEnvironmentVariable(named = "LONGO_ADMISSION_CRASH_TEST_URL", matches = ".+")
class AtomicAdmissionCrashConformanceTest {
    private static DataSource database;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String KEY = "original-key";
    private static final byte[] INTENT = "original-admission-intent".getBytes(StandardCharsets.UTF_8);
    @TempDir Path temporary;

    @BeforeAll
    static void schema() {
        database = ManagedV1ConsumerConformanceTest.database("LONGO_ADMISSION_CRASH_TEST_URL");
        DurablePostgresFixture.migrate(database);
    }

    @ParameterizedTest(name = "commitReturned={0}: SIGKILL preserves atomic admission and original retry")
    @ValueSource(booleans = {false, true})
    void forcedDeathBeforeOrAfterCommitRecoversOriginalIntentWithoutDuplicateAdmission(boolean committed)
            throws Exception {
        Path state = Files.createDirectory(temporary.resolve(committed ? "after-commit" : "before-commit"));
        String scope = UUID.randomUUID().toString();
        Path prepareLog = state.resolve("prepare.log"), recoverLog = state.resolve("recover.log");
        long baselineRuns = count(database,
                "SELECT count(*) FROM cf_durable_run WHERE ? IS NOT NULL", scope);
        Process first = launch("prepare", state, scope, committed, prepareLog), second = null;
        try {
            awaitCheckpoint(first, state.resolve("checkpoint.json"), prepareLog);
            JsonNode original = JSON.readTree(Files.readAllBytes(state.resolve("checkpoint.json")));
            assertThat(original.path("pid").asLong()).isEqualTo(first.pid());
            assertThat(original.path("stagedRun").asLong()).isOne();
            assertThat(original.path("stagedAdmission").asLong()).isOne();
            assertThat(original.path("stagedInput").asLong()).isOne();
            assertThat(Files.readAllLines(state.resolve("prepare-invocations.txt")))
                .containsExactly(Long.toString(first.pid()));
            String stagedRun = original.path("runId").asString();
            Map<String, Object> beforeKill = observe(scope, stagedRun);
            assertVisible(beforeKill, committed ? 1L : 0L);
            assertThat(beforeKill.get("totalRuns")).isEqualTo(baselineRuns + (committed ? 1 : 0));
            String originalReceipt = (String) beforeKill.get("receipt");
            first.destroyForcibly();
            assertThat(first.waitFor(10, TimeUnit.SECONDS)).as("owned admission JVM actually died").isTrue();
            assertThat(first.exitValue()).isNotZero();
            assertThat(Files.exists(state.resolve("prepare-closed")))
                .as("the killed JVM did not execute its finally path").isFalse();
            Map<String, Object> afterKill = observe(scope, stagedRun);
            assertThat(afterKill).isEqualTo(beforeKill);
            second = launch("recover", state, scope, committed, recoverLog);
            assertThat(second.pid()).isNotEqualTo(first.pid());
            assertThat(second.waitFor(90, TimeUnit.SECONDS)).as("bounded recovery in a different JVM").isTrue();
            assertThat(second.exitValue()).withFailMessage("Recovery failed: %s", log(recoverLog)).isZero();
            JsonNode recovered = JSON.readTree(Files.readAllBytes(state.resolve("recovered.json")));
            assertThat(recovered.path("pid").asLong()).isEqualTo(second.pid());
            assertThat(recovered.path("preparations").asInt()).isEqualTo(committed ? 0 : 1);
            assertThat(recovered.path("scope").asString()).isEqualTo(scope);
            assertThat(recovered.path("requestId").asString()).isEqualTo(KEY);
            assertThat(recovered.path("sameReceiptAfterRetry").asBoolean()).isTrue();
            assertThat(Files.readAllLines(state.resolve("prepare-invocations.txt")))
                .isEqualTo(committed ? List.of(Long.toString(first.pid()))
                        : List.of(Long.toString(first.pid()), Long.toString(second.pid())));
            String recoveredRun = recovered.path("runId").asString();
            Map<String, Object> afterRecovery = observe(scope, recoveredRun);
            assertVisible(afterRecovery, 1L);
            assertThat(afterRecovery.get("totalRuns")).isEqualTo(baselineRuns + 1);
            if (committed) {
                assertThat(recoveredRun).isEqualTo(stagedRun);
                assertThat(afterRecovery.get("receipt")).isEqualTo(originalReceipt);
                assertThat(afterRecovery).isEqualTo(beforeKill);
            } else {
                assertThat(recoveredRun).isNotEqualTo(stagedRun);
                assertThat(count(database,
                        "SELECT count(*) FROM cf_durable_run WHERE run_id::text=?", stagedRun)).isZero();
            }
            var oracle = new LinkedHashMap<String, Object>();
            oracle.put("scope", "INTEGRATION_TEST_ONLY");
            oracle.put("commitReturnedBeforeKill", committed);
            oracle.put("baselineRuns", baselineRuns);
            oracle.put("original", original);
            oracle.put("recovered", recovered);
            oracle.put("beforeKill", beforeKill);
            oracle.put("afterKill", afterKill);
            oracle.put("afterRecovery", afterRecovery);
            oracle.put("prepareExitCode", first.exitValue());
            oracle.put("recoveryExitCode", second.exitValue());
            write(state.resolve("oracle.json"), oracle);
            // Finish the admitted no-op through the existing CF fixture, after all independent assertions.
            try (var fixture = new AtomicAdmissionProjectionConformanceTest.Fixture(
                    database, scope, database)) {
                fixture.complete(new ProcessRunId(recoveredRun), "finished");
                fixture.protocol.project(new ProcessRunId(recoveredRun), 10);
            }
        } finally {
            kill(first);
            kill(second);
            retain(state, committed);
        }
    }

    private static void assertVisible(Map<String, Object> values, long expected) {
        for (String key : new String[] {"runCount", "admissionCount", "inputCount", "headPosition"}) {
            assertThat(values.get(key)).as(key).isEqualTo(expected);
        }
    }

    private static Map<String, Object> observe(String scope, String run) throws Exception {
        DataSource source = database;
        var values = new LinkedHashMap<String, Object>();
        values.put("totalRuns", count(source, "SELECT count(*) FROM cf_durable_run WHERE ? IS NOT NULL", scope));
        values.put("runCount", count(source, "SELECT count(*) FROM cf_durable_run WHERE run_id::text=?", run));
        values.put("admissionCount", count(source, "SELECT count(*) FROM cfa_durable_admission WHERE scope_id=?", scope));
        values.put("inputCount", count(source,
                "SELECT count(*) FROM cfa_durable_session_fact WHERE scope_id=? AND origin_kind='INPUT'", scope));
        values.put("headPosition", count(source,
                "SELECT coalesce(max(head_position),0) FROM cfa_durable_session_head WHERE scope_id=?", scope));
        try (var connection = source.getConnection(); var query = connection.prepareStatement(
                "SELECT row_to_json(a)::text FROM cfa_durable_admission a WHERE scope_id=? AND request_id=?")) {
            connection.setReadOnly(true);
            query.setString(1, scope); query.setString(2, KEY);
            try (var row = query.executeQuery()) {
                values.put("receipt", row.next() ? row.getString(1) : null);
                assertThat(row.next()).isFalse();
            }
        }
        return values;
    }

    private static long count(DataSource source, String sql, String value) throws Exception {
        try (var connection = source.getConnection()) {
            connection.setReadOnly(true);
            return count(connection, sql, value);
        }
    }

    private static long count(Connection connection, String sql, String value) throws Exception {
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, value);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static DataSource cut(DataSource source, Path state, String scope, boolean committed,
            AtomicBoolean armed, AtomicReference<String> run) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    try {
                        Object result = method.invoke(source, arguments);
                        if (!(result instanceof Connection connection)) return result;
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                                (ignored, operation, values) -> {
                                    try {
                                        if (operation.getName().equals("commit") && armed.compareAndSet(true, false)) {
                                            var checkpoint = new LinkedHashMap<String, Object>();
                                            checkpoint.put("pid", ProcessHandle.current().pid());
                                            checkpoint.put("scope", scope);
                                            checkpoint.put("runId", run.get());
                                            checkpoint.put("stagedRun", count(connection,
                                                    "SELECT count(*) FROM cf_durable_run WHERE run_id::text=?", run.get()));
                                            checkpoint.put("stagedAdmission", count(connection,
                                                    "SELECT count(*) FROM cfa_durable_admission WHERE scope_id=?", scope));
                                            checkpoint.put("stagedInput", count(connection,
                                                    "SELECT count(*) FROM cfa_durable_session_fact WHERE scope_id=? AND origin_kind='INPUT'", scope));
                                            if (committed) connection.commit();
                                            checkpoint.put("commitReturned", committed);
                                            write(state.resolve("checkpoint.json"), checkpoint);
                                            System.out.println("ADMISSION_COMMIT_CUT_READY");
                                            if (!new CountDownLatch(1).await(120, TimeUnit.SECONDS)) {
                                                throw new AssertionError("Parent failed to kill owned admission JVM");
                                            }
                                        }
                                        return operation.invoke(connection, values);
                                    } catch (InvocationTargetException failure) { throw failure.getCause(); }
                                });
                    } catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            schema();
            String mode = args[0], scope = args[2];
            Path state = Path.of(args[1]);
            boolean committed = Boolean.parseBoolean(args[3]);
            var armed = new AtomicBoolean();
            var staged = new AtomicReference<String>();
            var preparations = new AtomicInteger();
            try (var fixture = new AtomicAdmissionProjectionConformanceTest.Fixture(
                    mode.equals("prepare") ? cut(database, state, scope, committed, armed, staged) : database, scope, database)) {
                var receipt = fixture.protocol.submit(KEY, INTENT, Optional.of(new SessionTarget("session", 0)), () -> {
                    preparations.incrementAndGet();
                    try {
                        Files.writeString(state.resolve("prepare-invocations.txt"), ProcessHandle.current().pid() + "\n",
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    var prepared = fixture.prepare();
                    staged.set(prepared.run().runId().value());
                    armed.set(mode.equals("prepare"));
                    return prepared;
                });
                assertThat(mode).isEqualTo("recover");
                var retried = fixture.protocol.submit(KEY, INTENT, Optional.of(new SessionTarget("session", 0)), () -> {
                    throw new AssertionError("Original accepted retry must not prepare again");
                });
                assertThat(retried).isEqualTo(receipt);
                assertThat(fixture.protocol.lookup(KEY, INTENT)).contains(receipt);
                assertThatThrownBy(() -> fixture.protocol.submit(KEY, "changed".getBytes(StandardCharsets.UTF_8),
                        Optional.of(new SessionTarget("session", 0)), () -> {
                            throw new AssertionError("Changed intent must not prepare");
                        }))
                    .isInstanceOfSatisfying(DurableAgentProtocolException.class,
                            failure -> assertThat(failure.failure()).isEqualTo(DurableAgentProtocolException.Failure.INTENT_CONFLICT));
                write(state.resolve("recovered.json"), Map.of("pid", ProcessHandle.current().pid(), "scope", receipt.scope(),
                        "requestId", receipt.requestId(), "runId", receipt.runId().value(),
                        "acceptedAt", receipt.acceptedAt().toString(), "preparations", preparations.get(),
                        "sameReceiptAfterRetry", retried.equals(receipt)));
            } finally {
                Files.writeString(state.resolve(mode + "-closed"), "closed");
            }
        }
    }

    private static Process launch(String mode, Path state, String scope, boolean committed, Path log) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m",
                "-cp", classpath, Probe.class.getName(), mode, state.toString(), scope, Boolean.toString(committed))
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static void awaitCheckpoint(Process child, Path file, Path log) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < until) {
            if (Files.exists(file) && log(log).contains("ADMISSION_COMMIT_CUT_READY")) return;
            assertThat(child.isAlive()).withFailMessage("Preparation failed: %s", log(log)).isTrue();
            Thread.sleep(25);
        }
        throw new AssertionError("Admission commit cut timed out: " + log(log));
    }

    private static String log(Path path) throws Exception {
        if (!Files.exists(path)) return "";
        try (var input = Files.newInputStream(path)) {
            return new String(input.readNBytes(262144), StandardCharsets.UTF_8);
        }
    }

    private static void write(Path file, Object value) throws Exception {
        Path staged = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(staged, JSON.writeValueAsBytes(value));
        Files.move(staged, file, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void kill(Process process) throws Exception {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void retain(Path state, boolean committed) throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination == null) return;
        Path output = Files.createDirectories(Path.of(destination).resolve(committed ? "admission-after-commit" : "admission-before-commit"));
        try (var files = Files.list(state)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Files.copy(file, output.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
