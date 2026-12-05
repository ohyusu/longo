package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import com.alibaba.compileflow.durable.spi.store.DurableDigests;
import java.sql.Connection;
import java.util.ArrayList;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.postgres.DurableAgentEmissionSource;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Actual dump/restore of stale CF+Longo state against an independent, newer business authority.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_RECOVERY_ADMIN_URL", matches = ".+")
class PostgresRestoreDrillConformanceTest {
    @Test
    void oldBackupRequiresWriterIsolationAndIndependentReceiptWatermarkBeforeRecovery() throws Exception {
        try (Databases databases = new Databases()) {
            var source = databases.create("source");
            var restored = databases.create("restored");
            var business = databases.create("business");
            DurablePostgresFixture.migrate(source);
            Flyway
                .configure()
                .dataSource(business)
                .locations("classpath:db/longo-business/postgres")
                .load()
                .migrate();
            try (var connection = business.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE drill_writer (id text PRIMARY KEY, active boolean NOT NULL)");
                statement.execute("INSERT INTO drill_writer VALUES ('original',true)");
                statement.execute(
                        "CREATE TABLE drill_business_watermark (position bigserial PRIMARY KEY, business_key text NOT NULL)");
            }
            String scope = UUID.randomUUID().toString();
            var operation = new BusinessOperation(scope, "order-1", "refund-original",
                    BusinessOperation.digest("refund", "order-1", "100"));
            var receipts = new PostgresBusinessReceipts(business, scope, 5);
            var model = new ScriptedModel("restore-model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("call"), "",
                        List.of(new ToolCall(ToolCallId.of("refund"), "refund", "{}")))));
            var tool = Tool
                .builder("refund")
                .description("Permanently receipted refund")
                .inputSchema("{\"type\":\"object\"}")
                .effect(EffectKind.WRITE)
                .completesRun()
                .timeout(Duration.ofMinutes(1))
                .synchronous((invocation, context) -> {
                    throw new AssertionError("Use exact durable adapter");
                })
                .build();
            var agent =
                    Agent
                .builder()
                .id("restore-agent")
                .version("1")
                .instructions("Refund once")
                .model(model)
                .tool(tool)
                .build();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean originalWriterEnabled = new AtomicBoolean(true);
            AtomicBoolean recoveryApproved = new AtomicBoolean(false);
            AtomicInteger dispatches = new AtomicInteger();
            AtomicInteger reconciliations = new AtomicInteger();
            var binding = DurableToolBinding.reconcile(new ResolvedTool(ContributionIdentity.of("harness.agent:"
                                    + "restore-agent", "1"), tool), "b".repeat(64),
                    EffectRecoveryPlan.reconcile(1, 20, Duration.ofMillis(100), Duration.ofSeconds(30)),
                    (invocation, context) -> {
                        dispatches.incrementAndGet();
                        if (!originalWriterEnabled.get()) {
                            throw new AssertionError("Restored deployment must not redispatch");
                        }
                        entered.countDown();
                        try {
                            if (!release.await(30, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Backup did not finish");
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Backup gate interrupted", interrupted);
                        }
                        return ToolResult.success(receipts.execute(operation, connection -> {
                            requireOriginalWriter(connection);
                            try (var insert =
                            connection.prepareStatement("INSERT INTO drill_business_watermark(business_key) VALUES (?)")) {
                                insert.setString(1, operation.businessKey());
                                insert.executeUpdate();
                            }
                            return "refunded:100";
                        }));
                    },
                    (invocation, context) -> {
                        reconciliations.incrementAndGet();
                        return recoveryApproved.get()
                        ? receipts.query(operation).reconcile(operation)
                        : EffectReconcileOutcome.unknown();
                    });
            var deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
            var sourceStore = new PostgresDurableStore(source);
            RunId id = RunId.of(UUID.randomUUID().toString());
            byte[] intent = "original refund request".getBytes(StandardCharsets.UTF_8);
            DurableAgentReceipt admission;
            Path dump = databases.artifacts.resolve("old-cf-cfa.dump");
            long beforeWatermark;
            long oldLastSequence;
            try (var original = host(source, scope, deployment)) {
                var nativeAdmission = PostgresDurableAdmission.bind(original.engine());
                var originalProtocol = new PostgresDurableAgentProtocol(scope, nativeAdmission);
                admission = originalProtocol.submit("request", intent, Optional.of(
                        new PostgresDurableAgentProtocol.SessionTarget("session", 0)), () -> {
                    var prepared = original.agents().prepare(id, deployment, AgentRequest.text("refund once"));
                    var nativeStart = original.agents().prepareNative(prepared);
                    return new PostgresDurableAgentProtocol.PreparedAdmission(nativeAdmission.prepare(nativeStart.runId(),
                                    nativeStart.definition(), nativeStart.input()),
                            new DurableStore.Emission("restore.input/v1", new DurableStore.Envelope(intent)));
                });
                original.start();
                assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
                beforeWatermark = watermark(business);
                assertThat(beforeWatermark).isZero();
                oldLastSequence = sourceStore.listEmissions(new ProcessRunId(id.value()), 0, 256).lastSequence();
                databases.dump(source, dump);
                release.countDown();
                DurableAgentFaultFixture.await(() -> sourceStore
                            .findRun(new ProcessRunId(id.value()))
                            .orElseThrow()
                            .status()
                            .isTerminal(), "original post-backup completion");
                assertThat(original.agents().result(id)).isInstanceOf(DurableAgentResult.Completed.class);
                assertThat(originalProtocol.project(new ProcessRunId(id.value()), 256).settled()).isTrue();
            } finally {
                release.countDown();
            }
            long targetWatermark = watermark(business);
            assertThat(targetWatermark).isEqualTo(beforeWatermark + 1);
            originalWriterEnabled.set(false);
            try (var connection = business.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("UPDATE drill_writer SET active=false WHERE id='original'");
            }
            databases.isolate(source);
            assertThatThrownBy(source::getConnection).isInstanceOf(SQLException.class);
            var lateOperation =
                    new BusinessOperation(scope, "order-late", "late-original-writer", BusinessOperation.digest("late"));
            assertThatThrownBy(() -> receipts.execute(lateOperation, connection -> {
                requireOriginalWriter(connection);
                return "unsafe";
            })).isInstanceOf(IllegalStateException.class);
            assertThat(watermark(business)).isEqualTo(targetWatermark);
            databases.restore(restored, dump);
            var restoredStore = new PostgresDurableStore(restored);
            try (var recovering = host(restored, scope, deployment)) {
                var protocol =
                        new PostgresDurableAgentProtocol(scope,
                                PostgresDurableAdmission.bind(recovering.engine()));
                assertThat(protocol.lookup("request", intent)).contains(admission);
                var staleRun = restoredStore.findRun(new ProcessRunId(id.value())).orElseThrow();
                assertThat(staleRun.status().isTerminal()).isFalse();
                assertThat(restoredStore.listEmissions(staleRun.runId(), 0, 256).lastSequence()).isEqualTo(oldLastSequence);
                assertThat(protocol.inspect(staleRun.runId()).orElseThrow().settled()).isFalse();
                // Construction is deliberately inactive: classification precedes all worker acquisition.
                for (var uncertain : List.of(BusinessProof.Kind.UNKNOWN, BusinessProof.Kind.UNVERIFIABLE)) {
                    assertThat(BusinessProof.unresolved(operation, uncertain).reconcile(operation))
                        .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
                    assertThat(recoveryApproved).isFalse();
                    assertThat(dispatches).hasValue(1);
                    assertThat(model.requests()).hasSize(1);
                    assertThat(restoredStore.findRun(staleRun.runId()).orElseThrow().status()).isEqualTo(staleRun.status());
                }
                var verified = receipts.query(operation);
                assertThat(verified.kind()).isEqualTo(BusinessProof.Kind.OPERATION_RESULT);
                assertThat(verified.result().orElseThrow().requireTextOnly()).isEqualTo("refunded:100");
                assertThat(watermark(business)).isEqualTo(targetWatermark);
                recoveryApproved.set(true);
                recovering.start();
                DurableAgentFaultFixture.await(() -> restoredStore
                            .findRun(staleRun.runId())
                            .orElseThrow()
                            .status()
                            .isTerminal(), "restored reconciliation completion");
                assertThat(recovering.agents().result(id))
                    .isInstanceOfSatisfying(DurableAgentResult.Completed.class, result -> assertThat(result
                        .result()
                        .text())
                        .isEqualTo("refunded:100"));
                assertThat(protocol.project(staleRun.runId(), 256).settled()).isTrue();
                assertThat(protocol.lookup("request", intent)).contains(admission);
            }
            assertThat(dispatches).hasValue(1);
            assertThat(model.requests()).hasSize(1);
            assertThat(reconciliations.get()).isPositive();
            assertThat(watermark(business)).isEqualTo(targetWatermark);
            Files.writeString(databases.artifacts.resolve("evidence.json"),
                    """
                    {"backup":"old-cf-cfa.dump","backupSha256":"%s","acceptedPrefixAtBackup":%d,"writerIsolated":true,"targetWriterFenced":true,
                     "unknownBlocked":true,"unverifiableBlocked":true,"businessWatermarkBefore":%d,
                     "businessWatermarkAfter":%d,"businessDispatches":%d,"modelCalls":%d,"reconciliations":%d,
                     "restoredAdmissionPreserved":true,"restoredProjectionSettled":true}
                    """
                        .formatted(DurableDigests.sha256(Files.readAllBytes(
                                        dump)), oldLastSequence, beforeWatermark, targetWatermark, dispatches.get(),
                                model.requests().size(), reconciliations.get()));
        }
    }

    private static DurableAgentHost host(PGSimpleDataSource database, String scope, DurableAgentDeployment deployment) {
        var evidence = new PostgresDurableEvidenceStore(database, scope, 5);
        return new DurableAgentHost(new PostgresDurableStore(database), evidence, digest -> Optional.of(deployment),
                event -> {}, Clock.systemUTC(),
                config -> config
                    .worker(
                            new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                    .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(100), 100)),
                "e".repeat(64), DurableAgentPublication.ACCEPTED_PREFIX);
    }

    private static void requireOriginalWriter(Connection connection) throws SQLException {
        try (var query = connection.prepareStatement("SELECT active FROM drill_writer WHERE id='original' FOR UPDATE");
                var rows = query.executeQuery()) {
            if (!rows.next() || !rows.getBoolean(1)) {
                throw new SQLException("Original target writer is fenced");
            }
        }
    }

    private static long watermark(PGSimpleDataSource database) throws SQLException {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows = query.executeQuery("SELECT coalesce(max(position),0) FROM drill_business_watermark")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static final class Databases implements AutoCloseable {
        final String adminUrl = System.getenv("LONGO_RECOVERY_ADMIN_URL");
        final URI address = URI.create(adminUrl.substring("jdbc:".length()));
        final String user = System.getenv().getOrDefault("LONGO_RECOVERY_ADMIN_USER", "postgres");
        final String password = System.getenv().getOrDefault("LONGO_RECOVERY_ADMIN_PASSWORD", "");
        final String binaries = System
            .getenv()
            .getOrDefault("LONGO_POSTGRES_BIN", "/opt/homebrew/opt/postgresql@17/bin");
        final PGSimpleDataSource admin = dataSource(adminUrl);
        final List<String> owned = new ArrayList<>();
        final String suffix = UUID.randomUUID().toString().replace("-", "");
        final Path artifacts = Path.of("target", "postgres-restore-drill", suffix);

        Databases() throws Exception {
            Files.createDirectories(artifacts);
        }

        PGSimpleDataSource dataSource(String url) {
            var database = new PGSimpleDataSource();
            database.setURL(url);
            database.setUser(user);
            database.setPassword(password);
            database.setConnectTimeout(3);
            database.setSocketTimeout(10);
            return database;
        }

        PGSimpleDataSource create(String role) throws Exception {
            String name = "cfa_dr_" + role + "_" + suffix;
            try (var connection = admin.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE " + name);
                owned.add(name);
            }
            return dataSource("jdbc:postgresql://" + address.getHost() + ":" + address.getPort() + "/" + name);
        }

        void isolate(PGSimpleDataSource source) throws Exception {
            String name = source.getDatabaseName();
            if (!owned.contains(name)) {
                throw new IllegalArgumentException("Only drill-owned databases may be isolated");
            }
            try (var connection = admin.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("ALTER DATABASE " + name + " ALLOW_CONNECTIONS false");
                try (var kill =
                        connection.prepareStatement(
                                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname=?")) {
                    kill.setString(1, name);
                    kill.execute();
                }
            }
        }

        void dump(PGSimpleDataSource source, Path file) throws Exception {
            command("pg_dump",
                    List.of("--format=custom", "--no-owner", "--no-privileges", "--file",
                            file.toAbsolutePath().toString(), "--dbname", source.getDatabaseName()));
        }

        void restore(PGSimpleDataSource destination, Path file) throws Exception {
            command("pg_restore",
                    List.of("--exit-on-error", "--no-owner", "--no-privileges", "--dbname",
                            destination.getDatabaseName(), file.toAbsolutePath().toString()));
        }

        void command(String program, List<String> arguments) throws Exception {
            var command = new ArrayList<String>();
            command.add(Path.of(binaries, program).toString());
            command.addAll(List.of("--host", address.getHost(), "--port", Integer.toString(address.getPort()),
                    "--username", user, "--no-password"));
            command.addAll(arguments);
            var builder = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(artifacts.resolve(program + ".log").toFile());
            builder.environment().put("PGPASSWORD", password);
            try (var ownedProcess = new OwnedProcess(builder.start())) {
                Process process = ownedProcess.process();
                try {
                    if (!process.waitFor(45, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(program + " timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
                assertThat(process.exitValue()).as(program + " log: " + artifacts.resolve(program + ".log")).isZero();
            }
        }

        private record OwnedProcess(Process process) implements AutoCloseable {
            @Override
            public void close() {
                boolean interrupted = Thread.interrupted();
                try {
                    if (!process.isAlive()) {
                        return;
                    }
                    process.destroyForcibly();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (process.isAlive()) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) {
                            throw new IllegalStateException("Owned restore command did not stop");
                        }
                        try {
                            process.waitFor(remaining, TimeUnit.NANOSECONDS);
                        } catch (InterruptedException ignored) {
                            interrupted = true;
                        }
                    }
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        @Override
        public void close() throws SQLException {
            Throwable failure = null;
            for (String name : owned) {
                try (var connection = admin.getConnection();
                        var statement = connection.createStatement()) {
                    statement.execute("DROP DATABASE " + name + " WITH (FORCE)");
                } catch (SQLException | RuntimeException | Error cleanup) {
                    if (failure == null) {
                        failure = cleanup;
                    } else if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            if (failure instanceof SQLException sql) {
                throw sql;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }
    }
}
