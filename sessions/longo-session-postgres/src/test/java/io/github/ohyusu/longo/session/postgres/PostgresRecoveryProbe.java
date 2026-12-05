package io.github.ohyusu.longo.session.postgres;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicit domain recovery proof; never selected by default.
 */
final class PostgresRecoveryProbe {
    private static final String NAMESPACE = "recovery-probe";
    private static final SessionId SESSION_ID = SessionId.of("recovery-session");
    private static final Instant CREATED_AT = Instant.parse("2026-08-03T01:02:03.123456789Z");

    @Test
    void seedsOrVerifiesTheRecoveredDatabase() throws SQLException {
        if (!Boolean.getBoolean("longo.test.postgres.allowRecovery")) {
            throw new IllegalStateException("PostgreSQL recovery probe requires allowRecovery=true");
        }
        String phase = requiredProperty("longo.test.postgres.recoveryPhase");
        String scenario = requiredProperty("longo.test.postgres.recoveryScenario");
        if (!scenario.matches("[a-z][a-z0-9-]{0,31}")) {
            throw new IllegalArgumentException("recoveryScenario must be a stable lowercase identifier");
        }
        PGSimpleDataSource dataSource = postgresDataSource();
        requireDedicatedDatabase(dataSource, requiredProperty("longo.test.postgres.database"));

        switch (phase) {
            case "seed" -> seed(dataSource, scenario);
            case "verify" -> verify(dataSource, scenario);
            default -> throw new IllegalArgumentException("recoveryPhase must be seed or verify");
        }
    }

    private static void seed(DataSource dataSource, String scenario) {
        migrate(dataSource);
        PostgresSessionStore store = new PostgresSessionStore(dataSource, NAMESPACE);
        assertThat(PostgresSessionTestPages.load(store, SESSION_ID))
            .isEqualTo(PostgresSessionTestPages.page(SESSION_ID, List.of()));
        SessionCommit seeded = store.append(SESSION_ID, 0, expectedEntries()).toCompletableFuture().join();
        assertThat(seeded.head().version()).isEqualTo(2);
        assertThat(seeded.previousVersion()).isZero();
        assertThat(seeded.appendedEntryCount()).isEqualTo(2);
        System.out.printf("PostgreSQL recovery source seeded: " + "scenario=%s version=2 entries=2%n", scenario);
    }

    private static void verify(DataSource dataSource, String scenario) throws SQLException {
        // The current generation-two V1 installation must survive recovery.
        assertThat(appliedMigrationCount(dataSource)).isEqualTo(1);
        assertThat(messageIdentityIndexValid(dataSource)).isTrue();

        PostgresSessionStore store = new PostgresSessionStore(dataSource, NAMESPACE);
        assertThat(PostgresSessionTestPages.load(store, SESSION_ID)).isEqualTo(expectedPage());

        SessionEntry appended = new SessionEntry(3, RunId.of("recovery-run-2"),
                AgentMessage.user(MessageId.of("recovery-follow-up"), "continue-after-recovery"),
                CREATED_AT.plusNanos(2), Map.of("restored", "true"));
        SessionCommit recovered = store.append(SESSION_ID, 2, List.of(appended)).toCompletableFuture().join();
        assertThat(recovered.head().version()).isEqualTo(3);
        assertThat(PostgresSessionTestPages.load(store, SESSION_ID).entries())
            .containsExactly(expectedEntries().get(0), expectedEntries().get(1), appended);
        System.out.printf("PostgreSQL recovery verified: " + "scenario=%s version=3 entries=3%n", scenario);
    }

    private static List<SessionEntry> expectedEntries() {
        ToolCallId callId = ToolCallId.of("recovery-tool-call");
        ToolCall call = new ToolCall(callId, "inventory.lookup", "{\"sku\":\"A-1\"}",
                Map.of("provider.call-id", "recovery-provider-1"));
        SessionEntry assistant = new SessionEntry(1, RunId.of("recovery-run-1"),
                AgentMessage
                    .builder(MessageId.of("recovery-assistant"), MessageRole.ASSISTANT)
                    .text("checking inventory")
                    .toolCalls(List.of(call))
                    .metadata(Map.of("provider", "recovery-recorded"))
                    .build(), CREATED_AT, Map.of("kind", "assistant"));
        SessionEntry tool = new SessionEntry(2, RunId.of("recovery-run-1"),
                AgentMessage.toolStructured(MessageId.of("recovery-tool-result"), callId, "available",
                        "{\"available\":true,\"quantity\":7}",
                        ToolResultFact.from("inventory.lookup", ToolResult.success("available")), Map.of()),
                CREATED_AT.plusNanos(1), Map.of("kind", "tool"));
        return List.of(assistant, tool);
    }

    private static SessionPage expectedPage() {
        return PostgresSessionTestPages.page(SESSION_ID, expectedEntries());
    }

    private static PGSimpleDataSource postgresDataSource() {
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        postgres.setUrl(requiredProperty("longo.test.postgres.url"));
        postgres.setUser(System.getProperty("longo.test.postgres.user", ""));
        postgres.setPassword(System.getProperty("longo.test.postgres.password", ""));
        postgres.setConnectTimeout(3);
        postgres.setSocketTimeout(5);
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
        assertThat(configuration.load().migrate().success).isTrue();
    }

    private static int appliedMigrationCount(DataSource dataSource) throws SQLException {
        String sql = "SELECT count(*) FROM " + PostgresSessionStore.MIGRATION_HISTORY_TABLE + " WHERE success";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet result = statement.executeQuery()) {
            assertThat(result.next()).isTrue();
            int count = result.getInt(1);
            assertThat(result.next()).isFalse();
            return count;
        }
    }

    private static boolean messageIdentityIndexValid(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        SELECT idx.indisvalid AND idx.indisready
                          FROM pg_index idx
                          JOIN pg_class relation
                            ON relation.oid = idx.indexrelid
                         WHERE relation.relname =
                               'compileflow_agent_session_entry_message_id_uk'
                        """);
                ResultSet result = statement.executeQuery()) {
            assertThat(result.next()).isTrue();
            boolean valid = result.getBoolean(1);
            assertThat(result.next()).isFalse();
            return valid;
        }
    }

    private static void requireDedicatedDatabase(DataSource dataSource, String expected) throws SQLException {
        if (!expected.matches("[a-z][a-z0-9_]{0,62}") || expected.equals("postgres") || expected.startsWith("template")) {
            throw new IllegalArgumentException("Recovery probe requires a dedicated database name");
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT current_database()");
                ResultSet result = statement.executeQuery()) {
            if (!result.next() || !expected.equals(result.getString(1)) || result.next()) {
                throw new IllegalStateException("Connected database does not match dedicated target");
            }
        }
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required system property: " + name);
        }
        return value;
    }
}
