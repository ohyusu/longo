package io.github.ohyusu.longo.session.postgres;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionPage;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicit PostgreSQL process-restart proof. The class name deliberately does
 * not match Failsafe's default patterns: a caller must provide both the test
 * selector and the destructive restart opt-in.
 */
final class PostgresRestartRecoveryProbe {
    private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);

    @Test
    void reconnectsTheSamePoolAndStoreAfterPostgresRestarts() throws Exception {
        if (!Boolean.getBoolean("longo.test.postgres.allowRestart")) {
            throw new IllegalStateException("PostgreSQL restart probe requires allowRestart=true");
        }
        String containerId = requiredProperty("longo.test.postgres.containerId");
        if (!containerId.matches("[a-f0-9]{12,64}")) {
            throw new IllegalArgumentException(
                    "PostgreSQL container ID must be a 12-64 character " + "lowercase hexadecimal Docker ID");
        }

        PGSimpleDataSource postgres = postgresDataSource();
        String database = requiredProperty("longo.test.postgres.database");
        requireDedicatedDatabase(postgres, database);
        migrate(postgres);
        assertGenerationTwo(postgres);

        HikariConfig configuration = new HikariConfig();
        configuration.setPoolName("longo-session-restart");
        configuration.setDataSource(postgres);
        configuration.setMinimumIdle(1);
        configuration.setMaximumPoolSize(2);
        configuration.setConnectionTimeout(500);
        configuration.setValidationTimeout(250);
        configuration.setInitializationFailTimeout(5_000);

        try (HikariDataSource pool = new HikariDataSource(configuration)) {
            PostgresSessionStore store = new PostgresSessionStore(pool, "restart-probe", 64L * 1024 * 1024, 100_000,
                    Duration.ofSeconds(2), Duration.ofSeconds(1));
            SessionId sessionId = SessionId.of("restart-" + UUID.randomUUID());
            Instant firstServerStart = serverStart(pool);

            SessionCommit seeded =
                    store.append(sessionId, 0, List.of(entry(1, "before-restart"))).toCompletableFuture().join();
            assertThat(seeded.head().version()).isEqualTo(1);

            restartContainer(containerId);
            Instant secondServerStart = awaitRecovery(pool, store, sessionId, firstServerStart);
            assertGenerationTwo(pool);

            SessionCommit appended =
                    store.append(sessionId, 1, List.of(entry(2, "after-restart"))).toCompletableFuture().join();
            assertThat(appended.head().version()).isEqualTo(2);
            assertThat(PostgresSessionTestPages.load(store, sessionId).entries())
                .extracting(entry -> entry.message().requireTextOnly())
                .containsExactly("before-restart", "after-restart");
            assertThat(secondServerStart).isNotEqualTo(firstServerStart);
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();

            System.out.printf("PostgreSQL restart recovery verified: " + "same-pool=1 same-store=1 version=%d%n",
                    appended.head().version());
        }
    }

    private static void assertGenerationTwo(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT singleton, generation, entry_schema FROM compileflow_agent_session_schema");
                ResultSet result = statement.executeQuery()) {
            assertThat(result.next()).isTrue();
            assertThat(result.getBoolean(1)).isTrue();
            assertThat(result.getInt(2)).isEqualTo(2);
            assertThat(result.getString(3)).isEqualTo("compileflow-agent-session-entry/5");
            assertThat(result.next()).isFalse();
        }
    }

    private static PGSimpleDataSource postgresDataSource() {
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        postgres.setUrl(requiredProperty("longo.test.postgres.url"));
        postgres.setUser(System.getProperty("longo.test.postgres.user", ""));
        postgres.setPassword(System.getProperty("longo.test.postgres.password", ""));
        postgres.setConnectTimeout(2);
        postgres.setSocketTimeout(2);
        postgres.setTcpKeepAlive(true);
        return postgres;
    }

    private static void migrate(DataSource dataSource) {
        FluentConfiguration configuration = Flyway
            .configure()
            .dataSource(dataSource)
            .locations(PostgresSessionStore.MIGRATION_LOCATION)
            .table(PostgresSessionStore.MIGRATION_HISTORY_TABLE)
            .initSql("SET statement_timeout = '10s'");
        configuration.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
        Flyway flyway = configuration.load();
        assertThat(flyway.migrate().success).isTrue();
    }

    private static Instant awaitRecovery(DataSource dataSource, PostgresSessionStore store, SessionId sessionId,
            Instant firstServerStart) throws InterruptedException {
        long deadline = System.nanoTime() + RECOVERY_TIMEOUT.toNanos();
        Throwable lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                Instant currentStart = serverStart(dataSource);
                SessionPage recovered = PostgresSessionTestPages.load(store, sessionId);
                if (!currentStart.equals(firstServerStart) && recovered.head().version() == 1
                        && recovered.entries().get(0).message().requireTextOnly().equals("before-restart")) {
                    return currentStart;
                }
            } catch (SQLException | RuntimeException failure) {
                lastFailure = failure;
            }
            Thread.sleep(200);
        }
        AssertionError timeout = new AssertionError("PostgreSQL did not recover within " + RECOVERY_TIMEOUT);
        if (lastFailure != null) {
            timeout.addSuppressed(lastFailure);
        }
        throw timeout;
    }

    private static Instant serverStart(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT pg_postmaster_start_time()");
                ResultSet result = statement.executeQuery()) {
            if (!result.next()) {
                throw new SQLException("PostgreSQL did not report its server start time");
            }
            Instant started = result.getTimestamp(1).toInstant();
            if (result.next()) {
                throw new SQLException("PostgreSQL reported duplicate server start times");
            }
            return started;
        }
    }

    private static void restartContainer(String containerId) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("docker", "restart", containerId).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                throw new IOException("Timed out restarting PostgreSQL container " + containerId);
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) {
                throw new IOException("Could not restart PostgreSQL container: " + output);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            terminateRestartProcess(process);
        }
    }

    private static void terminateRestartProcess(Process process) {
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            while (process.isAlive()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    process.waitFor(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException interruption) {
                    interrupted = true;
                }
            }
            assertThat(process.isAlive()).as("Restart command must physically exit before fixture cleanup").isFalse();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static SessionEntry entry(long sequence, String text) {
        return new SessionEntry(sequence, RunId.of("restart-run-" + sequence),
                AgentMessage.user(MessageId.of("restart-message-" + sequence), text), Instant.now(), Map.of());
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required system property: " + name);
        }
        return value;
    }

    private static void requireDedicatedDatabase(DataSource dataSource, String expected) throws SQLException {
        if (expected.equals("postgres") || expected.startsWith("template")) {
            throw new IllegalArgumentException("Restart probe refuses a system database: " + expected);
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT current_database()");
                ResultSet result = statement.executeQuery()) {
            if (!result.next() || !expected.equals(result.getString(1)) || result.next()) {
                throw new IllegalStateException("Connected database does not match dedicated target");
            }
        }
    }
}
