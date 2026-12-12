package io.github.ohyusu.longo.session.postgres;

import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.session.codec.SessionEntryCodec;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import java.util.logging.Logger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Generation-two persistence checks against an explicitly dedicated real PostgreSQL database.
 */
class PostgresSessionGeneration2IT {
    private static final String SCHEMA = "compileflow-agent-session-entry/5";
    private static final Instant TIME = Instant.parse("2026-10-24T01:02:03.123456789Z");
    private static final String SECRET = "private-jdbc-detail-must-not-escape";
    private DataSource dataSource;

    @BeforeEach
    void freshDatabase() throws SQLException {
        if (!Boolean.getBoolean("longo.test.postgres.allowClean")) {
            throw new IllegalStateException("Generation-two IT requires explicit allowClean=true");
        }
        String database = required("longo.test.postgres.database");
        if (!database.matches("[a-z][a-z0-9_]{0,62}") || database.equals("postgres") || database.startsWith("template")) {
            throw new IllegalArgumentException("Dedicated database required");
        }
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        postgres.setUrl(required("longo.test.postgres.url"));
        postgres.setUser(System.getProperty("longo.test.postgres.user", ""));
        postgres.setPassword(System.getProperty("longo.test.postgres.password", ""));
        postgres.setConnectTimeout(3);
        postgres.setSocketTimeout(10);
        dataSource = postgres;
        assertThat(scalar("SELECT current_database()")).isEqualTo(database);
        reset();
    }

    @Test
    void freshMigrationHasOneExactGenerationMarkerAndByteaColumns() throws SQLException {
        assertThat(
                scalar("SELECT count(*)::text FROM " + PostgresSessionStore.MIGRATION_HISTORY_TABLE + " WHERE success"))
            .isEqualTo("1");
        assertThat(
                scalar(
                        "SELECT singleton::text || ':' || generation || ':' || entry_schema" + " FROM compileflow_agent_session_schema"))
            .isEqualTo("true:2:" + SCHEMA);
        assertThat(scalar("SELECT count(*)::text FROM compileflow_agent_session_schema")).isEqualTo("1");
        assertThat(
                scalar(
                        "SELECT count(*)::text FROM information_schema.columns WHERE table_schema='public'"
                        + " AND table_name IN ('compileflow_agent_session', 'compileflow_agent_session_entry')"
                        + " AND column_name IN ('namespace_key','session_key','message_key','entry_payload')"
                        + " AND data_type='bytea'"))
            .isEqualTo("6");
        assertThat(
                scalar(
                        "SELECT is_generated FROM information_schema.columns WHERE table_schema='public'"
                        + " AND table_name='compileflow_agent_session_entry' AND column_name='payload_bytes'"))
            .isEqualTo("ALWAYS");
    }

    @Test
    void repeatedMigrationKeepsCurrentRowsSchemaAndIndex() throws SQLException {
        SessionId id = SessionId.of("current-session");
        SessionEntry retained = entry(1, "current-message", "retained");
        PostgresSessionStore store = new PostgresSessionStore(dataSource, "current-tenant");
        store.append(id, 0, List.of(retained)).toCompletableFuture().join();
        String header = scalar("SELECT row_to_json(t)::text FROM compileflow_agent_session t");
        String entries = scalar("SELECT json_agg(t)::text FROM compileflow_agent_session_entry t");

        assertThat(flyway().load().migrate().migrationsExecuted).isZero();

        assertThat(scalar("SELECT row_to_json(t)::text FROM compileflow_agent_session t")).isEqualTo(header);
        assertThat(scalar("SELECT json_agg(t)::text FROM compileflow_agent_session_entry t")).isEqualTo(entries);
        assertThat(PostgresSessionTestPages.load(new PostgresSessionStore(dataSource, "current-tenant"), id).entries())
            .containsExactly(retained);
        assertThat(scalar("SELECT generation::text FROM compileflow_agent_session_schema")).isEqualTo("2");
        assertThat(scalar("SELECT count(*)::text FROM " + PostgresSessionStore.MIGRATION_HISTORY_TABLE + " WHERE success"))
            .isEqualTo("1");
        assertThat(scalar("SELECT indisvalid::text FROM pg_index WHERE indexrelid="
                + "'compileflow_agent_session_entry_message_id_uk'::regclass")).isEqualTo("true");
    }

    @Test
    void allThreeIdentityKeysPreserveExactUtf16UnitsWithoutReplacementOrNormalization() throws SQLException {
        List<String> keys = List.of("key\0tail", "key\uD800tail", "key\uD801tail", "key\uDC00tail", "key?tail",
                "key\uFFFDtail", "key\u00E9tail", "keye\u0301tail");
        SessionId fixed = SessionId.of("same-session");
        for (String key : keys) {
            SessionEntry value = entry(1, "same-message", "body-" + keys.indexOf(key));
            PostgresSessionStore store = new PostgresSessionStore(dataSource, key);
            store.append(fixed, 0, List.of(value)).toCompletableFuture().join();
            assertThat(PostgresSessionTestPages.load(new PostgresSessionStore(dataSource, key), fixed).entries())
                .containsExactly(value);
            assertRawKey("namespace_key", key, key, fixed);
        }
        PostgresSessionStore sessions = new PostgresSessionStore(dataSource, "session-keys");
        for (String key : keys) {
            SessionId id = SessionId.of(key);
            SessionEntry value = entry(1, "same-message", "session-" + keys.indexOf(key));
            sessions.append(id, 0, List.of(value)).toCompletableFuture().join();
            assertThat(PostgresSessionTestPages.load(sessions, id).entries()).containsExactly(value);
            assertRawKey("session_key", key, "session-keys", id);
        }
        PostgresSessionStore messages = new PostgresSessionStore(dataSource, "message-keys");
        List<SessionEntry> values = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            values.add(entry(i + 1, keys.get(i), "message-" + i));
        }
        messages.append(fixed, 0, values).toCompletableFuture().join();
        assertThat(PostgresSessionTestPages.load(messages, fixed).entries()).containsExactlyElementsOf(values);
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT message_key FROM"
                        + " compileflow_agent_session_entry WHERE namespace_key=? AND session_key=? ORDER BY sequence")) {
            statement.setBytes(1, keyBytes("message-keys"));
            statement.setBytes(2, keyBytes(fixed.value()));
            try (ResultSet result = statement.executeQuery()) {
                for (String key : keys) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getBytes(1)).isEqualTo(keyBytes(key));
                }
                assertThat(result.next()).isFalse();
            }
        }
    }

    @Test
    void retainsThe160CodeUnitWrapperBoundaryAndDatabaseByteaBounds() throws SQLException {
        for (String key : List.of("x".repeat(160), "\uD83D\uDE00".repeat(80))) {
            SessionId id = SessionId.of(key);
            SessionEntry value = entry(1, key, "boundary");
            PostgresSessionStore store = new PostgresSessionStore(dataSource, key);
            store.append(id, 0, List.of(value)).toCompletableFuture().join();
            assertThat(PostgresSessionTestPages.load(store, id).entries()).containsExactly(value);
            assertRawKey("namespace_key", key, key, id);
            assertThatThrownBy(() -> new PostgresSessionStore(dataSource, key + "x")).isInstanceOf(
                    IllegalArgumentException.class);
            assertThatThrownBy(() -> SessionId.of(key + "x")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> MessageId.of(key + "x")).isInstanceOf(IllegalArgumentException.class);
        }
        for (int length : List.of(0, 1, 3, 322)) {
            assertThatThrownBy(() -> {
                try (Connection connection = dataSource.getConnection();
                        PreparedStatement statement = connection.prepareStatement(
                                "INSERT INTO compileflow_agent_session" + " (namespace_key,session_key) VALUES (?,?)")) {
                    statement.setBytes(1, new byte[length]);
                    statement.setBytes(2, keyBytes("direct-invalid-key"));
                    statement.executeUpdate();
                }
            }).isInstanceOf(SQLException.class);
        }
    }

    @Test
    void persistsSharedCodecBytesAndLfChargeAndReopensContinuationWithoutCalls() throws SQLException {
        String namespace = "codec\0tenant";
        SessionId id = SessionId.of("codec\uD800session");
        SessionEntry value = new SessionEntry(1, RunId.of("run-exact"),
                AgentMessage.assistantWithContinuation(MessageId.of("assistant\0id"), "answer\nwith\0content", List.of(),
                        new ProviderContinuation("provider", Optional.of("model"), "provider.continuation/1",
                                "opaque\uD800state")), TIME, Map.of("key", "value"));
        byte[] encoded = SessionEntryCodec.encode(id, value, SessionEntryCodec.MAX_ENTRY_BYTES);
        new PostgresSessionStore(dataSource, namespace).append(id, 0, List.of(value)).toCompletableFuture().join();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT entry_schema,entry_payload,"
                        + "payload_bytes,message_key FROM compileflow_agent_session_entry"
                        + " WHERE namespace_key=? AND session_key=?")) {
            statement.setBytes(1, keyBytes(namespace));
            statement.setBytes(2, keyBytes(id.value()));
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo(SCHEMA);
                assertThat(result.getBytes(2)).isEqualTo(encoded);
                assertThat(result.getLong(3)).isEqualTo(encoded.length + 1L);
                assertThat(result.getBytes(4)).isEqualTo(keyBytes(value.message().id().value()));
                assertThat(result.next()).isFalse();
            }
        }
        assertThat(scalar("SELECT payload_bytes::text FROM compileflow_agent_session"))
            .isEqualTo(Long.toString(encoded.length + 1L));
        assertThat(PostgresSessionTestPages.load(new PostgresSessionStore(dataSource, namespace), id).entries())
            .containsExactly(value);
    }

    @Test
    void exactAndAdjacentQuotasChargeCompleteSharedEntriesPlusOneLfEach() throws SQLException {
        SessionId id = SessionId.of("quota");
        SessionEntry first = entry(1, "first", "x".repeat(1200));
        SessionEntry second = entry(2, "second", "second");
        long charge = SessionEntryCodec.encode(id, first, SessionEntryCodec.MAX_ENTRY_BYTES).length + 1L;
        long total = charge + SessionEntryCodec.encode(id, second, SessionEntryCodec.MAX_ENTRY_BYTES).length + 1L;
        for (long budget : List.of(charge - 1, charge, charge + 1)) {
            String namespace = "quota-" + budget;
            PostgresSessionStore store = new PostgresSessionStore(dataSource, namespace, budget, 100);
            if (budget < charge) {
                assertRejected(() -> store.append(id, 0, List.of(first)), "session.too-large");
                assertThat(store.head(id).toCompletableFuture().join().version()).isZero();
            } else {
                assertThat(store.append(id, 0, List.of(first)).toCompletableFuture().join().head().version()).isEqualTo(
                        1);
                assertRejected(() -> store.append(id, 1, List.of(second)), "session.too-large");
                assertThat(PostgresSessionTestPages.load(store, id).entries()).containsExactly(first);
            }
        }
        for (long budget : List.of(total - 1, total, total + 1)) {
            PostgresSessionStore store = new PostgresSessionStore(dataSource, "total-" + budget, budget, 100);
            store.append(id, 0, List.of(first)).toCompletableFuture().join();
            if (budget < total) {
                assertRejected(() -> store.append(id, 1, List.of(second)), "session.too-large");
                assertThat(PostgresSessionTestPages.load(store, id).entries()).containsExactly(first);
            } else {
                store.append(id, 1, List.of(second)).toCompletableFuture().join();
                assertThat(PostgresSessionTestPages.load(store, id).entries()).containsExactly(first, second);
            }
        }
    }

    @Test
    void invalidAndOversizeBatchesFailBeforeOpeningAnyConnection() {
        FaultDataSource counted = new FaultDataSource(dataSource, Fault.NONE);
        PostgresSessionStore store = new PostgresSessionStore(counted, "preflight", 1024, 2);
        SessionId id = SessionId.of("preflight");
        assertRejected(() -> store.append(id, 0, List.of(entry(1, "large", "x".repeat(4000)))), "session.too-large");
        PostgresSessionStore duplicateStore = new PostgresSessionStore(counted, "preflight", 64L * 1024 * 1024, 2);
        assertRejected(() -> duplicateStore.append(id, 0,
                        List.of(entry(1, "duplicate", "one"), entry(2, "duplicate", "two"))),
                "session.duplicate-message-id");
        assertThat(counted.connections).isZero();
    }

    @Test
    void everyOperationRejectsMissingOrUnknownGenerationMetadata() throws SQLException {
        List<String> mutations = List.of("DELETE FROM compileflow_agent_session_schema",
                "ALTER TABLE compileflow_agent_session_schema DROP COLUMN generation",
                "DROP TABLE compileflow_agent_session_schema",
                "ALTER TABLE compileflow_agent_session_schema DROP CONSTRAINT compileflow_agent_session_schema_generation_check;"
                + " UPDATE compileflow_agent_session_schema SET generation=3",
                "ALTER TABLE compileflow_agent_session_schema DROP CONSTRAINT compileflow_agent_session_schema_entry_schema_check;"
                + " UPDATE compileflow_agent_session_schema SET entry_schema='compileflow-agent-session-entry/999'");
        for (String mutation : mutations) {
            reset();
            PostgresSessionStore store = new PostgresSessionStore(dataSource, "meta");
            SessionId id = SessionId.of("meta");
            store.append(id, 0, List.of(entry(1, "retained", "retained"))).toCompletableFuture().join();
            execute(mutation);
            assertFailure(() -> store.head(id), "session.unsupported-schema");
            assertFailure(() -> store.page(SessionCursor.start(id), 10), "session.unsupported-schema");
            assertFailure(() -> store.append(id, 1, List.of()), "session.unsupported-schema");
            assertFailure(() -> store.append(id, 1, List.of(entry(2, "next", "next"))), "session.unsupported-schema");
            assertThat(scalar("SELECT version::text FROM compileflow_agent_session")).isEqualTo("1");
            assertThat(scalar("SELECT count(*)::text FROM compileflow_agent_session_entry")).isEqualTo("1");
        }
    }

    @Test
    void everyOperationRejectsUnloggedAuthorityEvenWhenMigrationAndGenerationRemainValid() throws SQLException {
        for (String table : List.of("compileflow_agent_session_schema", "compileflow_agent_session_entry",
                "compileflow_agent_session")) {
            reset();
            var store = new PostgresSessionStore(dataSource, "persistence");
            SessionId id = SessionId.of("persistence");
            SessionEntry original = entry(1, "retained", "retained");
            store.append(id, 0, List.of(original)).toCompletableFuture().join();
            boolean header = table.equals("compileflow_agent_session");
            if (header) {
                execute("ALTER TABLE compileflow_agent_session_entry SET UNLOGGED");
            }
            execute("ALTER TABLE " + table + " SET UNLOGGED");
            try {
                flyway().load().validate();
                assertThat(scalar("SELECT generation::text FROM compileflow_agent_session_schema")).isEqualTo("2");
                assertFailure(() -> store.head(id), "session.unsupported-schema");
                assertFailure(() -> store.page(SessionCursor.start(id), 10), "session.unsupported-schema");
                assertFailure(() -> store.append(id, 1, List.of()), "session.unsupported-schema");
                assertFailure(() -> store.append(id, 1, List.of(entry(2, "next", "next"))),
                        "session.unsupported-schema");
            } finally {
                execute("ALTER TABLE " + table + " SET LOGGED");
                if (header) {
                    execute("ALTER TABLE compileflow_agent_session_entry SET LOGGED");
                }
            }
            assertThat(PostgresSessionTestPages.load(store, id).entries()).containsExactly(original);
        }
    }

    @Test
    void payloadProjectionAndHeaderBoundTamperingFailClosed() throws SQLException {
        List<String> mutations = List.of("UPDATE compileflow_agent_session_entry SET entry_payload=decode('7b7d','hex')",
                "UPDATE compileflow_agent_session_entry SET message_key=decode('006200610064','hex')",
                "UPDATE compileflow_agent_session_entry SET sequence=2",
                "UPDATE compileflow_agent_session SET payload_bytes=4097",
                "UPDATE compileflow_agent_session SET payload_bytes=0",
                "UPDATE compileflow_agent_session_entry SET entry_payload="
                + "substring(entry_payload from 1 for octet_length(entry_payload)-1)");
        for (String mutation : mutations) {
            reset();
            PostgresSessionStore store = new PostgresSessionStore(dataSource, "tamper", 4096, 100);
            SessionId id = SessionId.of("tamper");
            store.append(id, 0, List.of(entry(1, "original", "retained"))).toCompletableFuture().join();
            execute(mutation);
            assertFailure(() -> store.page(SessionCursor.start(id), 10), "session.invalid-data");
        }
    }

    @Test
    void movingAnEntryWithoutChangingTheChargeBlocksReadsAndBothAppendForms() throws SQLException {
        SessionId id = SessionId.of("moved-entry");
        PostgresSessionStore store = new PostgresSessionStore(dataSource, "moved-entry", 4096, 100);
        store.append(id, 0, List.of(entry(1, "first", "retained"))).toCompletableFuture().join();
        execute("UPDATE compileflow_agent_session_entry SET sequence=3");

        assertFailure(() -> store.head(id), "session.invalid-data");
        assertFailure(() -> store.page(SessionCursor.start(id), 10), "session.invalid-data");
        assertFailure(() -> store.append(id, 1, List.of()), "session.invalid-data");
        assertFailure(() -> store.append(id, 1, List.of(entry(2, "second", "next"))), "session.invalid-data");
        assertThat(scalar("SELECT version::text FROM compileflow_agent_session")).isEqualTo("1");
        assertThat(scalar("SELECT count(*)::text FROM compileflow_agent_session_entry")).isEqualTo("1");
        assertThat(scalar("SELECT sequence::text FROM compileflow_agent_session_entry")).isEqualTo("3");
    }

    @Test
    void aLoweredHeaderChargeCannotBypassAppendCapacityChecks() throws SQLException {
        reset();
        SessionId id = SessionId.of("tampered-charge");
        PostgresSessionStore store = new PostgresSessionStore(dataSource, "tampered-charge", 4096, 100);
        SessionEntry first = entry(1, "first", "retained");
        store.append(id, 0, List.of(first)).toCompletableFuture().join();
        execute("UPDATE compileflow_agent_session SET payload_bytes=0");

        assertFailure(() -> store.append(id, 1, List.of(entry(2, "second", "next"))), "session.invalid-data");
        assertFailure(() -> store.head(id), "session.invalid-data");
    }

    @Test
    void commitAckLossRemainsUncertainEvenIfRollbackAlsoFailsWithoutRetry() {
        for (Fault fault : List.of(Fault.COMMIT_ACK, Fault.COMMIT_ACK_AND_ROLLBACK,
                Fault.COMMIT_ACK_AND_ROLLBACK_ERROR)) {
            FaultDataSource injected = new FaultDataSource(dataSource, fault);
            SessionId id = SessionId.of(fault.name());
            assertFailure(() -> new PostgresSessionStore(injected, "faults")
                        .append(id, 0, List.of(entry(1, "one", "committed"))), "session.commit-uncertain");
            assertThat(injected.connections).isEqualTo(1);
            assertThat(injected.commits).isEqualTo(1);
            assertThat(injected.rollbacks).isLessThanOrEqualTo(1);
            assertThat(injected.aborts).isEqualTo(1);
            assertThat(injected.closes).isEqualTo(1);
            PostgresSessionStore recovered = new PostgresSessionStore(dataSource, "faults");
            assertThat(PostgresSessionTestPages.load(recovered, id).entries()).containsExactly(
                    entry(1, "one", "committed"));
            assertThatThrownBy(() -> recovered
                .append(id, 0, List.of(entry(1, "retry", "retry")))
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(SessionConflictException.class);
        }
    }

    @Test
    void closeFailureAfterSuccessfulCommitCannotReverseCommittedResult() {
        for (Fault fault : List.of(Fault.CLOSE_AFTER_COMMIT, Fault.CLOSE_ERROR_AFTER_COMMIT)) {
            FaultDataSource injected = new FaultDataSource(dataSource, fault);
            SessionId id = SessionId.of("close-after-commit-" + fault.name());
            SessionEntry value = entry(1, "one", "committed");
            assertThat(new PostgresSessionStore(injected, "faults")
                .append(id, 0, List.of(value))
                .toCompletableFuture()
                .join()
                .head()
                .version())
                .isEqualTo(1);
            assertThat(injected.connections).isEqualTo(1);
            assertThat(injected.commits).isEqualTo(1);
            assertThat(injected.rollbacks).isZero();
            assertThat(injected.aborts).isZero();
            assertThat(injected.closes).isEqualTo(1);
            assertThat(PostgresSessionTestPages.load(new PostgresSessionStore(dataSource, "faults"), id).entries())
                .containsExactly(value);
        }
    }

    @Test
    void failedWriteAndRollbackAckLossAreClassifiedWithoutLeakingJdbcDetailOrRetry() {
        FaultDataSource injected = new FaultDataSource(dataSource, Fault.WRITE_AND_ROLLBACK);
        SessionId id = SessionId.of("rollback-loss");
        assertFailure(() -> new PostgresSessionStore(injected, "faults")
                    .append(id, 0, List.of(entry(1, "one", "not-committed"))), "session.rollback-uncertain");
        assertThat(injected.connections).isEqualTo(1);
        assertThat(injected.writeFailures).isEqualTo(1);
        assertThat(injected.commits).isZero();
        assertThat(injected.rollbacks).isEqualTo(1);
        assertThat(injected.aborts).isEqualTo(1);
        assertThat(injected.closes).isEqualTo(1);
        assertThat(new PostgresSessionStore(dataSource, "faults").head(id).toCompletableFuture().join().version()).isZero();
    }

    @Test
    void writeAckLossAndRejectedRollbackCannotCommitPendingEntriesDuringPoolReturn() throws SQLException {
        FaultDataSource injected = new FaultDataSource(dataSource, Fault.WRITE_ACK_AND_ROLLBACK_REJECTED);
        SessionId id = SessionId.of("unresolved-owned-write");
        assertFailure(() -> new PostgresSessionStore(injected, "faults")
                    .append(id, 0, List.of(entry(1, "one", "must-not-commit"))), "session.rollback-uncertain");

        assertThat(injected.connections).isEqualTo(1);
        assertThat(injected.writeFailures).isEqualTo(1);
        assertThat(injected.commits).isZero();
        assertThat(injected.rollbacks).isEqualTo(1);
        assertThat(injected.aborts).isEqualTo(1);
        assertThat(injected.closes).isEqualTo(1);
        assertThat(scalar("SELECT count(*)::text FROM compileflow_agent_session")).isEqualTo("0");
        assertThat(scalar("SELECT count(*)::text FROM compileflow_agent_session_entry")).isEqualTo("0");
    }

    private void assertRawKey(String column, String expected, String namespace, SessionId id) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT " + column + " FROM compileflow_agent_session WHERE namespace_key=? AND session_key=?")) {
            statement.setBytes(1, keyBytes(namespace));
            statement.setBytes(2, keyBytes(id.value()));
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getBytes(1)).isEqualTo(keyBytes(expected));
                assertThat(result.next()).isFalse();
            }
        }
    }

    private static void assertFailure(Supplier<? extends CompletionStage<?>> operation, String code) {
        Throwable outer = catchThrowable(() -> operation.get().toCompletableFuture().join());
        assertThat(outer).hasCauseInstanceOf(PostgresSessionStoreException.class);
        PostgresSessionStoreException failure = (PostgresSessionStoreException) outer.getCause();
        assertThat(failure.code()).isEqualTo(code);
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getSuppressed()).isEmpty();
        assertThat(failure.toString()).doesNotContain(SECRET);
    }

    private static void assertRejected(Supplier<? extends CompletionStage<?>> operation, String code) {
        Throwable outer = catchThrowable(() -> operation.get().toCompletableFuture().join());
        assertThat(outer).hasCauseInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) outer.getCause()).reasonCode()).isEqualTo(code);
    }

    private void reset() {
        Flyway migration = flyway().load();
        migration.clean();
        assertThat(migration.migrate().migrationsExecuted).isEqualTo(1);
    }

    private FluentConfiguration flyway() {
        FluentConfiguration configuration = Flyway
            .configure()
            .dataSource(dataSource)
            .locations(PostgresSessionStore.MIGRATION_LOCATION)
            .table(PostgresSessionStore.MIGRATION_HISTORY_TABLE)
            .initSql("SET statement_timeout = '10s'")
            .cleanDisabled(false);
        configuration.getConfigurationExtension(PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
        return configuration;
    }

    private String scalar(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet result = statement.executeQuery()) {
            assertThat(result.next()).isTrue();
            String value = result.getString(1);
            assertThat(result.next()).isFalse();
            return value;
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.execute();
        }
    }

    private static byte[] keyBytes(String value) {
        byte[] bytes = new byte[value.length() * 2];
        for (int i = 0; i < value.length(); i++) {
            bytes[2 * i] = (byte) (value.charAt(i) >>> 8);
            bytes[2 * i + 1] = (byte) value.charAt(i);
        }
        return bytes;
    }

    private static SessionEntry entry(long sequence, String messageId, String text) {
        return new SessionEntry(sequence, RunId.of("run-" + sequence), AgentMessage.user(MessageId.of(messageId), text),
                TIME.plusNanos(sequence), Map.of());
    }

    private static String required(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing property " + name);
        }
        return value;
    }

    private enum Fault {
        NONE,
        COMMIT_ACK,
        COMMIT_ACK_AND_ROLLBACK,
        COMMIT_ACK_AND_ROLLBACK_ERROR,
        CLOSE_AFTER_COMMIT,
        CLOSE_ERROR_AFTER_COMMIT,
        WRITE_AND_ROLLBACK,
        WRITE_ACK_AND_ROLLBACK_REJECTED
    }

    /**
     * Wraps actual JDBC connections; only named fault boundaries are intercepted.
     */
    private static final class FaultDataSource implements DataSource {
        private final DataSource delegate;
        private final Fault fault;
        private int connections;
        private int commits;
        private int rollbacks;
        private int aborts;
        private int closes;
        private int writeFailures;

        private FaultDataSource(DataSource delegate, Fault fault) {
            this.delegate = delegate;
            this.fault = fault;
        }

        @Override
        public Connection getConnection() throws SQLException {
            connections++;
            Connection actual = delegate.getConnection();
            boolean[] committed = {false};
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     arguments
                                                                                                                             ) -> {
                String name = method.getName();
                if (name.equals("commit")) {
                    commits++;
                }
                if (name.equals("rollback")) {
                    rollbacks++;
                    if (fault == Fault.WRITE_ACK_AND_ROLLBACK_REJECTED) {
                        throw new SQLException(SECRET + " rollback refused before resolution");
                    }
                }
                if (name.equals("abort")) {
                    aborts++;
                }
                if (name.equals("close")) {
                    closes++;
                    if (fault == Fault.WRITE_ACK_AND_ROLLBACK_REJECTED
                            && !actual.isClosed() && !actual.getAutoCommit()) {
                        // Model a pool that resets auto-commit without rolling back on return.
                        actual.setAutoCommit(true);
                    }
                }
                Object result;
                try {
                    result = method.invoke(actual, arguments);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
                if (name.equals("commit")) {
                    committed[0] = true;
                    if (fault == Fault.COMMIT_ACK || fault == Fault.COMMIT_ACK_AND_ROLLBACK
                            || fault == Fault.COMMIT_ACK_AND_ROLLBACK_ERROR) {
                        throw new SQLException(SECRET + " commit acknowledgement lost");
                    }
                }
                if (name.equals("rollback")
                        && (fault == Fault.WRITE_AND_ROLLBACK || fault == Fault.COMMIT_ACK_AND_ROLLBACK)) {
                    throw new SQLException(SECRET + " rollback acknowledgement lost");
                }
                if (name.equals("rollback") && fault == Fault.COMMIT_ACK_AND_ROLLBACK_ERROR) {
                    throw new AssertionError(SECRET + " rollback error after commit acknowledgement loss");
                }
                if (name.equals("close") && committed[0] && fault == Fault.CLOSE_ERROR_AFTER_COMMIT) {
                    throw new AssertionError(SECRET + " close error after confirmed commit");
                }
                if (name.equals("close") && committed[0] && fault == Fault.CLOSE_AFTER_COMMIT) {
                    throw new SQLException(SECRET + " close failed after commit");
                }
                if (name.equals("prepareStatement") && arguments != null && arguments[0] instanceof String sql
                        && sql.stripLeading().startsWith("INSERT INTO compileflow_agent_session_entry")
                        && (fault == Fault.WRITE_AND_ROLLBACK || fault == Fault.WRITE_ACK_AND_ROLLBACK_REJECTED)) {
                    return failWrite((PreparedStatement) result);
                }
                return result;
            });
        }

        private PreparedStatement failWrite(PreparedStatement actual) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                                          proxy,
                                                                                                                                                          method,
                                                                                                                                                          arguments
                                                                                                                                                  ) -> {
                if (List
                    .of("execute", "executeUpdate", "executeBatch", "executeLargeBatch", "executeLargeUpdate")
                    .contains(method.getName())) {
                    writeFailures++;
                    if (fault == Fault.WRITE_ACK_AND_ROLLBACK_REJECTED) {
                        try {
                            method.invoke(actual, arguments);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    }
                    throw new SQLException(SECRET + " injected write failure");
                }
                try {
                    return method.invoke(actual, arguments);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }

        @Override
        public Connection getConnection(String user, String password) throws SQLException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter writer) throws SQLException {
            delegate.setLogWriter(writer);
        }

        @Override
        public void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }

        @Override
        public <T> T unwrap(Class<T> type) throws SQLException {
            return delegate.unwrap(type);
        }

        @Override
        public boolean isWrapperFor(Class<?> type) throws SQLException {
            return delegate.isWrapperFor(type);
        }
    }
}
