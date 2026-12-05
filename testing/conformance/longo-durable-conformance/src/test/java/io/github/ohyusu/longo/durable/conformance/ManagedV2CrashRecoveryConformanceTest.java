package io.github.ohyusu.longo.durable.conformance;

import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import static org.assertj.core.api.Assertions.assertThat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parent-only fault controller and SQL oracle; all Agent execution belongs to child JVMs.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_CRASH_TEST_URL", matches = ".+")
class ManagedV2CrashRecoveryConformanceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir
    Path temporary;

    @Test
    void unknownCommittedWriteSurvivesForcedProcessDeathWithoutRedispatchOrReceiptReplacement() throws Exception {
        Path state = Files.createDirectory(temporary.resolve("original-material"));
        Path firstLog = temporary.resolve("prepare.log"), nextLog = temporary.resolve("recover.log");
        ManagedV2Databases databases = ManagedV2Databases.open("LONGO_MANAGED_V2_CRASH_TEST_URL");
        DataSource database = databases.source();
        Process first = launch("prepare", state, firstLog);
        Process second = null;
        Throwable primary = null;
        try {
            awaitCheckpoint(first, state.resolve("checkpoint.json"), firstLog, "MANAGED_V2_UNKNOWN_READY");
            JsonNode original = JSON.readTree(Files.readAllBytes(state.resolve("checkpoint.json")));
            assertThat(first.pid()).isEqualTo(Long.parseLong(original.path("pid").asText()));
            assertThat(first.isAlive()).isTrue();
            assertThat(
                    scalar(database,
                            "SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? "
                            + "AND unknown_since IS NOT NULL AND dispatch_attempts=1 AND review_required_at IS NULL",
                            original.path("runId").asText(), original.path("effectId").asText()))
                .isEqualTo(1);
            assertThat(
                    scalar(database,
                            "SELECT count(*) FROM cfa_durable_receipt WHERE run_id=? AND effect_id=? " + "AND operation='tool'",
                            original.path("runId").asText(), original.path("effectId").asText()))
                .isZero();
            assertBusiness(databases.targetAdmin());
            byte[] originalReceipt = Files.readAllBytes(state.resolve("target.receipt"));
            first.destroyForcibly();
            assertThat(first.waitFor(10, TimeUnit.SECONDS)).as("owned service process was actually killed").isTrue();
            assertThat(first.exitValue()).isNotZero();
            assertThat(Files.exists(state.resolve("prepare-closed")))
                .as("SIGKILL must not run the fixture close/finally path")
                .isFalse();
            assertBusiness(databases.targetAdmin());
            second = launch("recover", state, nextLog);
            assertThat(second.pid()).isNotEqualTo(first.pid());
            assertThat(second.waitFor(120, TimeUnit.SECONDS)).as("bounded new-JVM recovery").isTrue();
            assertThat(second.exitValue()).withFailMessage("New-JVM recovery failed: %s", boundedLog(nextLog)).isZero();
            assertThat(boundedLog(nextLog)).contains("MANAGED_V2_RECOVERY_QUERY_DENIED_NO_SOURCE_RECEIPT",
                    "MANAGED_V2_NEW_JVM_RECOVERY_PASSED");
            JsonNode recovered = JSON.readTree(Files.readAllBytes(state.resolve("recovered.json")));
            assertThat(recovered.path("receiptRef").asText()).isEqualTo(original.path("receiptRef").asText());
            assertThat(recovered.path("startupRef").asText()).isNotEqualTo(original.path("startupRef").asText());
            assertThat(Files.readAllBytes(state.resolve("target.receipt"))).containsExactly(originalReceipt);
            assertBusiness(databases.targetAdmin());
            assertThat(scalar(databases.targetAdmin(), "SELECT count(*) FROM cfa_refund.permission_grant "
                    + "WHERE action='TARGET_EXECUTE' AND NOT enabled")).isOne();
            assertThat(scalar(databases.targetAdmin(), "SELECT count(*) FROM cfa_refund.permission_grant "
                    + "WHERE action='TARGET_RECONCILE' AND enabled")).isOne();
            assertThat(
                    scalar(database,
                            "SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? "
                            + "AND status='COMPLETED' AND dispatch_attempts=1 AND reconcile_attempts>=2",
                            original.path("runId").asText(), original.path("effectId").asText()))
                .isEqualTo(1);
            assertThat(
                    scalar(database, "SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                            original.path("turnId").asText()))
                .isEqualTo(1);
            assertThat(scalar(database, "SELECT count(*) FROM cfa_durable_admission")).isEqualTo(1);
            assertThat(
                    scalar(database,
                            "SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND' AND application='APPLIED'"))
                .isEqualTo(1);
            retainOracle(original, recovered, database, databases.targetAdmin());
        } catch (Exception | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            cleanup(first, second, firstLog, nextLog, primary, "");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_CANCEL_CRASH_TEST_URL", matches = ".+")
    void originalWaitingTurnCanBeCancelledAfterForcedProcessDeathWithoutLateApprovalOrRedispatch() throws Exception {
        Path state = Files.createDirectory(temporary.resolve("original-wait"));
        Path firstLog = temporary.resolve("wait-prepare.log"), nextLog = temporary.resolve("wait-recover.log");
        ManagedV2Databases databases = ManagedV2Databases.open("LONGO_MANAGED_V2_CANCEL_CRASH_TEST_URL");
        DataSource database = databases.source();
        Process first = launch("prepare-wait", state, firstLog);
        Process second = null;
        Throwable primary = null;
        try {
            awaitCheckpoint(first, state.resolve("checkpoint.json"), firstLog, "MANAGED_V2_WAIT_READY");
            JsonNode original = JSON.readTree(Files.readAllBytes(state.resolve("checkpoint.json")));
            assertThat(first.pid()).isEqualTo(Long.parseLong(original.path("pid").asText()));
            assertThat(first.isAlive()).isTrue();
            assertOriginalWaiting(database, original);
            assertNoWrite(databases.targetAdmin());
            byte[] createReceipt = Files.readAllBytes(state.resolve("create.receipt"));
            byte[] submitReceipt = Files.readAllBytes(state.resolve("submit.receipt"));
            first.destroyForcibly();
            assertThat(first.waitFor(10, TimeUnit.SECONDS)).as("waiting service process was actually killed").isTrue();
            assertThat(first.exitValue()).isNotZero();
            assertThat(Files.exists(state.resolve("prepare-wait-closed")))
                .as("SIGKILL must not run the waiting fixture close/finally path").isFalse();
            assertOriginalWaiting(database, original);
            assertNoWrite(databases.targetAdmin());
            second = launch("cancel-wait", state, nextLog);
            assertThat(second.pid()).isNotEqualTo(first.pid());
            assertThat(second.waitFor(120, TimeUnit.SECONDS)).as("bounded new-JVM cancellation").isTrue();
            assertThat(second.exitValue()).withFailMessage("Wait recovery failed: %s", boundedLog(nextLog)).isZero();
            assertThat(boundedLog(nextLog)).contains("MANAGED_V2_WAIT_CANCEL_RECOVERY_PASSED");
            JsonNode recovered = JSON.readTree(Files.readAllBytes(state.resolve("recovered.json")));
            assertThat(recovered.path("runId").asText()).isEqualTo(original.path("runId").asText());
            assertThat(recovered.path("waitId").asText()).isEqualTo(original.path("waitId").asText());
            assertThat(recovered.path("preparedCallRef").asText()).isEqualTo(original.path("preparedCallRef").asText());
            assertThat(recovered.path("startupRef").asText()).isNotEqualTo(original.path("startupRef").asText());
            assertThat(Files.readAllBytes(state.resolve("create.receipt"))).containsExactly(createReceipt);
            assertThat(Files.readAllBytes(state.resolve("submit.receipt"))).containsExactly(submitReceipt);
            assertNoWrite(databases.targetAdmin());
            assertThat(scalar(database, "SELECT count(*) FROM cf_durable_run WHERE run_id::text=? "
                    + "AND status='CANCELLED'", original.path("runId").asText())).isEqualTo(1);
            assertThat(scalar(database, "SELECT count(*) FROM cf_durable_wait WHERE run_id::text=? AND wait_id::text=?",
                    original.path("runId").asText(), original.path("waitId").asText())).isEqualTo(1);
            assertThat(scalar(database, "SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isZero();
            assertThat(scalar(database, "SELECT count(*) FROM cfa_durable_command WHERE command_id=? "
                    + "AND kind='CANCEL_TURN' AND application='APPLIED' AND ack_basis='CANCEL_CALL_ACK' "
                    + "AND delivery_run_id::text=?", recovered.path("cancelCommandId").asText(),
                    original.path("runId").asText())).isEqualTo(1);
            assertThat(scalar(database, "SELECT count(*) FROM cfa_durable_inbox WHERE interaction_id=? "
                    + "AND binding_run_id::text=? AND source_wait_id::text=? AND interaction_state='CLOSED' "
                    + "AND close_basis='TARGET_CLOSED_KNOWLEDGE_UNKNOWN' AND close_evidence_ref IS NOT NULL "
                    + "AND decided_response_command_id IS NULL AND approval_fact_ref IS NULL",
                    original.path("interactionId").asText(), original.path("runId").asText(),
                    original.path("waitId").asText())).isEqualTo(1);
            assertThat(scalar(database, "SELECT count(*) FROM cfa_durable_admission")).isEqualTo(1);
            assertThat(scalar(database, "SELECT count(*) FROM cf_durable_effect WHERE element_id='tool'")).isEqualTo(1);
            assertThat(scalar(database, "SELECT count(*) FROM cfa_durable_receipt WHERE operation='tool'")).isEqualTo(1);
            retainWaitOracle(state, original, recovered, database, databases.targetAdmin());
        } catch (Exception | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            cleanup(first, second, firstLog, nextLog, primary, "wait-");
        }
    }

    private static void assertOriginalWaiting(DataSource database, JsonNode original) throws Exception {
        assertThat(scalar(database, "SELECT count(*) FROM cf_durable_wait WHERE run_id::text=? "
                + "AND wait_id::text=? AND resolution_kind IS NULL",
                original.path("runId").asText(), original.path("waitId").asText())).isEqualTo(1);
        assertThat(scalar(database, "SELECT count(*) FROM cfa_durable_inbox WHERE interaction_id=? "
                + "AND binding_run_id::text=? AND source_wait_id::text=? AND interaction_state='OPEN'",
                original.path("interactionId").asText(), original.path("runId").asText(),
                original.path("waitId").asText())).isEqualTo(1);
    }

    private static void assertNoWrite(DataSource target) throws Exception {
        assertThat(scalar(target, "SELECT count(*) FROM cfa_refund.refund")).isZero();
        assertThat(scalar(target, "SELECT count(*) FROM cfa_refund.refund_receipt")).isZero();
        assertThat(scalar(target, "SELECT count(*) FROM cfa_refund.approval_registry")).isZero();
        assertThat(scalar(target, "SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'"))
            .isEqualTo(500);
        assertThat(scalar(target, "SELECT version FROM cfa_refund.orders WHERE order_id='order'"))
            .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION);
    }

    private static void retainWaitOracle(Path state, JsonNode original, JsonNode recovered,
            DataSource database, DataSource target) throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination == null) {
            return;
        }
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("scope", "INTEGRATION_TEST_ONLY");
        evidence.put("original", original);
        evidence.put("recovered", recovered);
        evidence.put("refundCount", scalar(target, "SELECT count(*) FROM cfa_refund.refund"));
        evidence.put("targetReceiptCount", scalar(target, "SELECT count(*) FROM cfa_refund.refund_receipt"));
        evidence.put("targetApprovalCount", scalar(target, "SELECT count(*) FROM cfa_refund.approval_registry"));
        evidence.put("responseCommandCount", scalar(database, "SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'"));
        evidence.put("admissionCount", scalar(database, "SELECT count(*) FROM cfa_durable_admission"));
        evidence.put("toolEffectCount", scalar(database, "SELECT count(*) FROM cf_durable_effect WHERE element_id='tool'"));
        evidence.put("toolReceiptCount", scalar(database, "SELECT count(*) FROM cfa_durable_receipt WHERE operation='tool'"));
        Path root = Files.createDirectories(Path.of(destination));
        Files.write(root.resolve("v2-wait-crash-oracle.json"), JSON.writeValueAsBytes(evidence),
                StandardOpenOption.CREATE_NEW);
        for (String name : new String[] {"create.receipt", "submit.receipt", "cancel.receipt", "waiting-page.json",
                "session-binding.material"}) {
            Files.copy(state.resolve(name), root.resolve("v2-wait-crash-" + name));
        }
    }

    private static void cleanup(Process first, Process second, Path firstLog, Path nextLog, Throwable primary,
            String phasePrefix) throws Exception {
        Throwable failure = primary;
        for (Process process : new Process[] {first, second}) {
            try {
                killOwned(process);
            } catch (Exception | Error cleanup) {
                if (failure == null) {
                    failure = cleanup;
                } else if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
        }
        Path[] logs = {firstLog, nextLog};
        String[] phases = {phasePrefix + "prepare", phasePrefix + "recover"};
        for (int i = 0; i < logs.length; i++) {
            try {
                retainLog(logs[i], phases[i]);
            } catch (Exception | Error cleanup) {
                if (failure == null) {
                    failure = cleanup;
                } else if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
        }
        if (failure != primary) {
            if (failure instanceof Exception exception) {
                throw exception;
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }
    }

    private static Process launch(String mode, Path state, Path log) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx1g",
                "-Dsurefire.test.class.path=" + classpath, "-cp", classpath,
                ManagedV2ConsumerConformanceTest.CrashProbe.class.getName(), mode, state.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    }

    private static void awaitCheckpoint(Process child, Path checkpoint, Path log, String marker) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(120).toNanos();
        while (System.nanoTime() < until) {
            if (Files.exists(checkpoint) && boundedLog(log).contains(marker)) {
                return;
            }
            assertThat(child.isAlive()).withFailMessage("Preparation child exited: %s", boundedLog(log)).isTrue();
            Thread.sleep(25);
        }
        throw new AssertionError("Preparation checkpoint timed out: " + boundedLog(log));
    }

    private static void assertBusiness(DataSource target) throws Exception {
        assertThat(scalar(target, "SELECT count(*) FROM cfa_refund.refund")).isEqualTo(1);
        assertThat(scalar(target, "SELECT count(*) FROM cfa_refund.refund_receipt WHERE state='COMMITTED'")).isEqualTo(
                1);
        assertThat(scalar(target, "SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(
                400);
        assertThat(scalar(target, "SELECT version FROM cfa_refund.orders WHERE order_id='order'"))
            .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION + 1);
    }

    private static long scalar(DataSource source, String sql, Object... values) throws Exception {
        try (var connection = source.getConnection();
                var query = connection.prepareStatement(sql)) {
            connection.setReadOnly(true);
            for (int i = 0; i < values.length; i++) {
                query.setObject(i + 1, values[i]);
            }
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private static void retainOracle(JsonNode original, JsonNode recovered, DataSource database, DataSource target)
            throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination == null) {
            return;
        }
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("scope", "INTEGRATION_TEST_ONLY");
        evidence.put("original", original);
        evidence.put("recovered", recovered);
        evidence.put("refundCount", scalar(target, "SELECT count(*) FROM cfa_refund.refund"));
        evidence.put("committedReceiptCount",
                scalar(target, "SELECT count(*) FROM cfa_refund.refund_receipt WHERE state='COMMITTED'"));
        evidence.put("refundableMinor",
                scalar(target, "SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'"));
        evidence.put("orderVersion", scalar(target, "SELECT version FROM cfa_refund.orders WHERE order_id='order'"));
        evidence.put("dispatchAttempts",
                scalar(database,
                        "SELECT dispatch_attempts FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=?",
                        original.path("runId").asText(), original.path("effectId").asText()));
        evidence.put("reconcileAttempts",
                scalar(database,
                        "SELECT reconcile_attempts FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=?",
                        original.path("runId").asText(), original.path("effectId").asText()));
        Path root = Files.createDirectories(Path.of(destination));
        Files.write(root.resolve("v2-crash-oracle.json"), JSON.writeValueAsBytes(evidence),
                StandardOpenOption.CREATE_NEW);
    }

    private static String boundedLog(Path path) throws Exception {
        if (!Files.exists(path)) {
            return "";
        }
        try (var input = Files.newInputStream(path)) {
            return new String(input.readNBytes(262144), StandardCharsets.UTF_8);
        }
    }

    private static void killOwned(Process process) throws InterruptedException {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void retainLog(Path log, String phase) throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination != null && Files.exists(log)) {
            Path root = Files.createDirectories(Path.of(destination));
            String text = boundedLog(log).replaceAll("(?i)(password|token|authorization)=[^\\s]+", "$1=[redacted]");
            Files.writeString(root.resolve("v2-crash-" + phase + ".log"), text);
        }
    }
}
