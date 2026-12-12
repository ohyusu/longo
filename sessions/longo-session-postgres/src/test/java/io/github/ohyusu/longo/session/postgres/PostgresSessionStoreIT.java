package io.github.ohyusu.longo.session.postgres;

import org.assertj.core.api.Assertions;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.harness.session.SessionStoreConformanceCorpus;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL concurrency, recovery and isolation proof.
 */
class PostgresSessionStoreIT extends SessionStoreConformanceCorpus {
    private static final Instant PRECISE_TIME = Instant.parse("2026-08-02T12:34:56.123456789Z");
    private DataSource dataSource;

    @Override
    protected SessionStore newStore() {
        return new PostgresSessionStore(dataSource, "corpus-tenant");
    }

    @BeforeEach
    void migrateDedicatedDatabase() {
        if (!Boolean.getBoolean("longo.test.postgres.allowClean")) {
            throw new IllegalStateException(
                    "PostgreSQL integration requires an explicitly dedicated " + "database: set allowClean=true");
        }
        PGSimpleDataSource postgres = new PGSimpleDataSource();
        postgres.setUrl(requiredProperty("longo.test.postgres.url"));
        postgres.setUser(System.getProperty("longo.test.postgres.user", ""));
        postgres.setPassword(System.getProperty("longo.test.postgres.password", ""));
        dataSource = postgres;
        requireDedicatedDatabase(dataSource, requiredProperty("longo.test.postgres.database"));
        Flyway flyway = flywayConfiguration().load();
        flyway.clean();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
    }

    @Test
    void roundTripsEveryMessageFieldAndIsolatesNamespaces() {
        SessionId sessionId = SessionId.of("shared-id");
        PostgresSessionStore tenantA = new PostgresSessionStore(dataSource, "tenant-a");
        PostgresSessionStore tenantB = new PostgresSessionStore(dataSource, "tenant-b");
        ToolCall call = new ToolCall(ToolCallId.of("call-1"), "order.lookup", "{\"orderId\":\"A-1\"}",
                Map.of("provider.call-id", "provider-42"));
        SessionEntry assistant = new SessionEntry(1, RunId.of("run-1"),
                AgentMessage.assistantWithContinuation(MessageId.of("assistant-1"), "checking", List.of(call),
                        new ProviderContinuation("deepseek", Optional.of("deepseek-v4-pro"),
                                "deepseek.reasoning-content/1", "private-reasoning-state")), PRECISE_TIME,
                Map.of("kind", "assistant"));
        SessionEntry tool = new SessionEntry(2, RunId.of("run-1"),
                AgentMessage.toolStructured(MessageId.of("tool-1"), call.id(), "paid",
                        "{\"status\":\"PAID\",\"amount\":12.50}",
                        ToolResultFact.from("order.lookup", ToolResult.success("paid")), Map.of()),
                PRECISE_TIME.plusNanos(1), Map.of("kind", "tool"));

        SessionCommit committed = tenantA.append(sessionId, 0, List.of(assistant, tool)).toCompletableFuture().join();

        assertThat(committed.head().version()).isEqualTo(2);
        assertThat(committed.appendedEntryCount()).isEqualTo(2);
        assertThat(PostgresSessionTestPages.load(tenantA, sessionId).entries()).containsExactly(assistant, tool);
        assertThat(PostgresSessionTestPages.load(tenantB, sessionId))
            .isEqualTo(PostgresSessionTestPages.page(sessionId, List.of()));
    }

    @Test
    void cursorKeepsOneSnapshotWhileConcurrentAppendsContinue() {
        SessionId sessionId = SessionId.of("paged-snapshot");
        PostgresSessionStore store = new PostgresSessionStore(dataSource, "tenant");
        store.append(sessionId, 0, List.of(entry(1, "one"), entry(2, "two"))).toCompletableFuture().join();

        SessionPage first = store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join();
        store.append(sessionId, 2, List.of(entry(3, "three"))).toCompletableFuture().join();
        SessionPage second = store.page(first.nextCursor().orElseThrow(), 1).toCompletableFuture().join();

        assertThat(first.head().version()).isEqualTo(2);
        assertThat(second.head()).isEqualTo(first.head());
        assertThat(second.entries())
            .extracting(value -> value.message().requireTextOnly())
            .containsExactly("two");
        assertThat(second.complete()).isTrue();
        assertThat(store.head(sessionId).toCompletableFuture().join().version()).isEqualTo(3);
    }

    @Test
    void appendHotPathDoesNotQueryMessageIdentitiesOrReadPriorHistory() {
        SessionId sessionId = SessionId.of("bounded-append");
        new PostgresSessionStore(dataSource, "tenant")
            .append(sessionId, 0, List.of(entry(1, "one")))
            .toCompletableFuture()
            .join();
        RecordingStatementsDataSource recording = new RecordingStatementsDataSource(dataSource);
        PostgresSessionStore store = new PostgresSessionStore(recording, "tenant");

        SessionCommit commit = store.append(sessionId, 1, List.of(entry(2, "two"), entry(3, "three")))
            .toCompletableFuture().join();

        assertThat(commit.head().version()).isEqualTo(3);
        assertThat(recording.statements())
            .noneMatch(sql -> sql.stripLeading().startsWith("SELECT") && sql.contains("entry_payload"));
        assertThat(recording.statements().stream()
            .filter(sql -> sql.stripLeading().startsWith("SELECT") && sql.contains("message_key = ?"))
            .count()).isZero();
    }

    @Test
    void allowsExactlyOneConcurrentWriterAcrossStoreInstances() throws Exception {
        SessionId sessionId = SessionId.of("concurrent");
        PostgresSessionStore first = new PostgresSessionStore(dataSource, "tenant");
        PostgresSessionStore second = new PostgresSessionStore(dataSource, "tenant");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var one = executor.submit(() -> appendAfterBarrier(first, sessionId, entry(1, "one"), ready, start));
            var two = executor.submit(() -> appendAfterBarrier(second, sessionId, entry(1, "two"), ready, start));
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Object> outcomes = List.of(one.get(), two.get());
            assertThat(outcomes).filteredOn(SessionCommit.class::isInstance).hasSize(1);
            assertThat(outcomes).filteredOn(SessionConflictException.class::isInstance).hasSize(1);
            assertThat(first.head(sessionId).toCompletableFuture().join().version()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsCapacityAndSequenceViolationsWithoutPartialMutation() {
        SessionId tooLarge = SessionId.of("too-large");
        PostgresSessionStore bounded = new PostgresSessionStore(dataSource, "tenant", 1_024, 1);

        assertThatThrownBy(() -> bounded
            .append(tooLarge, 0, List.of(entry(1, "x".repeat(2_000))))
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(SessionAppendRejectedException.class);
        assertThat(rowCount("compileflow_agent_session", tooLarge)).isZero();

        SessionId wrongSequence = SessionId.of("wrong-sequence");
        assertThatThrownBy(() -> bounded
            .append(wrongSequence, 0, List.of(entry(2, "wrong")))
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThat(rowCount("compileflow_agent_session", wrongSequence)).isZero();
    }

    @Test
    void rejectsDuplicateMessageIdentityWithoutPartialMutation() {
        SessionId sessionId = SessionId.of("duplicate-message");
        PostgresSessionStore store = new PostgresSessionStore(dataSource, "tenant");
        store.append(sessionId, 0, List.of(entry(1, "one"))).toCompletableFuture().join();
        SessionPage before = PostgresSessionTestPages.load(store, sessionId);
        long payloadBytesBefore = storedPayloadBytes(sessionId);
        SessionEntry duplicate = new SessionEntry(3, RunId.of("run-duplicate"),
                AgentMessage.user(MessageId.of("message-1"), "duplicate"), PRECISE_TIME.plusNanos(3), Map.of());

        Throwable failure = Assertions.catchThrowable(() -> store
            .append(sessionId, 1, List.of(entry(2, "new"), duplicate))
            .toCompletableFuture()
            .join());

        assertThat(failure).hasCauseInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) failure.getCause()).reasonCode())
            .isEqualTo("session.duplicate-message-id");
        assertThat(store.head(sessionId).toCompletableFuture().join()).isEqualTo(before.head());
        assertThat(PostgresSessionTestPages.load(store, sessionId)).isEqualTo(before);
        assertThat(storedPayloadBytes(sessionId)).isEqualTo(payloadBytesBefore);
        assertThat(rowCount("compileflow_agent_session_entry", sessionId)).isEqualTo(1);
    }

    @Test
    void treatsCommitResponseLossAsUnknownAndResolvesByReload() {
        SessionId sessionId = SessionId.of("commit-response-loss");
        PostgresSessionStore uncertain =
                new PostgresSessionStore(new CommitResponseLossDataSource(dataSource), "tenant");

        assertThatThrownBy(() -> uncertain
            .append(sessionId, 0, List.of(entry(1, "committed")))
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(PostgresSessionStoreException.class);

        PostgresSessionStore recovered = new PostgresSessionStore(dataSource, "tenant");
        assertThat(recovered.head(sessionId).toCompletableFuture().join().version()).isEqualTo(1);
        assertThatThrownBy(() -> recovered
            .append(sessionId, 0, List.of(entry(1, "retry")))
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(SessionConflictException.class);
    }

    @Test
    void treatsConnectionLossBeforeCommitAsUnknownAndResolvesByReload() {
        SessionId sessionId = SessionId.of("connection-loss-before-commit");
        PostgresSessionStore disconnected =
                new PostgresSessionStore(new TerminateBeforeCommitDataSource(dataSource), "tenant");

        Throwable failure = Assertions.catchThrowable(() -> disconnected
            .append(sessionId, 0, List.of(entry(1, "not-committed")))
            .toCompletableFuture()
            .join());

        assertThat(failure).hasCauseInstanceOf(PostgresSessionStoreException.class);
        assertThat(((PostgresSessionStoreException) failure.getCause()).code()).isEqualTo("session.commit-uncertain");

        PostgresSessionStore recovered = new PostgresSessionStore(dataSource, "tenant");
        assertThat(PostgresSessionTestPages.load(recovered, sessionId))
            .isEqualTo(PostgresSessionTestPages.page(sessionId, List.of()));
        assertThat(recovered
            .append(sessionId, 0, List.of(entry(1, "safe-retry")))
            .toCompletableFuture()
            .join()
            .head()
            .version())
            .isEqualTo(1);
    }

    @Test
    void readsOneRepeatableSnapshotWhileAnotherWriterCommits() throws Exception {
        SessionId sessionId = SessionId.of("repeatable-read");
        PostgresSessionStore writer = new PostgresSessionStore(dataSource, "tenant");
        writer.append(sessionId, 0, List.of(entry(1, "before"))).toCompletableFuture().join();
        SessionPage before = PostgresSessionTestPages.load(writer, sessionId);
        PausedEntriesReadDataSource pausedDataSource = new PausedEntriesReadDataSource(dataSource);
        PostgresSessionStore reader = new PostgresSessionStore(pausedDataSource, "tenant");
        var executor = Executors.newSingleThreadExecutor();
        try {
            var pending = executor.submit(() -> PostgresSessionTestPages.load(reader, sessionId));
            assertThat(pausedDataSource.awaitEntriesRead()).isTrue();

            assertThat(writer
                .append(sessionId, 1, List.of(entry(2, "after")))
                .toCompletableFuture()
                .join()
                .head()
                .version())
                .isEqualTo(2);
            pausedDataSource.resumeEntriesRead();

            assertThat(pending.get(2, TimeUnit.SECONDS)).isEqualTo(before);
            assertThat(writer.head(sessionId).toCompletableFuture().join().version()).isEqualTo(2);
        } finally {
            pausedDataSource.resumeEntriesRead();
            executor.shutdownNow();
        }
    }

    @Test
    void failsClosedWhenHeaderAndEntriesDisagree() throws SQLException {
        SessionId sessionId = SessionId.of("corrupt");
        PostgresSessionStore store = new PostgresSessionStore(dataSource, "tenant");
        store.append(sessionId, 0, List.of(entry(1, "one"), entry(2, "two"))).toCompletableFuture().join();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        DELETE FROM compileflow_agent_session_entry
                         WHERE namespace_key = ? AND session_key = ? AND sequence = 2
                        """)) {
            statement.setBytes(1, exactKey("tenant"));
            statement.setBytes(2, exactKey(sessionId.value()));
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }

        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .cause().isInstanceOfSatisfying(PostgresSessionStoreException.class,
                    failure -> assertThat(failure.code()).isEqualTo("session.invalid-data"));
        assertThat(rowCount("compileflow_agent_session_entry", sessionId)).isEqualTo(1);
        assertThatThrownBy(() -> store.append(sessionId, 2, List.of(entry(3, "third"))).toCompletableFuture().join())
            .cause().isInstanceOfSatisfying(PostgresSessionStoreException.class,
                    failure -> assertThat(failure.code()).isEqualTo("session.invalid-data"));
        assertThat(rowCount("compileflow_agent_session_entry", sessionId)).isEqualTo(1);
    }

    @Test
    void boundsRowLockWaitAndLeavesTheCommittedSessionUnchanged() throws SQLException {
        SessionId sessionId = SessionId.of("lock-timeout");
        PostgresSessionStore store = new PostgresSessionStore(dataSource, "tenant");
        store.append(sessionId, 0, List.of(entry(1, "one"))).toCompletableFuture().join();

        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement statement = blocker.prepareStatement(
                    """
                    SELECT version FROM compileflow_agent_session
                     WHERE namespace_key = ? AND session_key = ? FOR UPDATE
                    """)) {
                statement.setBytes(1, exactKey("tenant"));
                statement.setBytes(2, exactKey(sessionId.value()));
                try (ResultSet result = statement.executeQuery()) {
                    assertThat(result.next()).isTrue();
                }
            }

            PostgresSessionStore bounded = new PostgresSessionStore(dataSource, "tenant", 64L * 1024 * 1024, 100_000,
                    Duration.ofSeconds(1), Duration.ofMillis(50));
            Throwable failure = Assertions.catchThrowable(() -> bounded
                .append(sessionId, 1, List.of(entry(2, "two")))
                .toCompletableFuture()
                .join());
            assertThat(failure).hasCauseInstanceOf(PostgresSessionStoreException.class);
            assertThat(((PostgresSessionStoreException) failure.getCause()).code()).isEqualTo("session.lock-timeout");
            blocker.rollback();
        }

        assertThat(store.head(sessionId).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void boundsConnectionPoolWaitAndRecoversAfterCapacityReturns() throws SQLException {
        HikariConfig configuration = new HikariConfig();
        configuration.setPoolName("longo-session-exhaustion");
        configuration.setDataSource(dataSource);
        configuration.setMinimumIdle(1);
        configuration.setMaximumPoolSize(1);
        configuration.setConnectionTimeout(250);
        configuration.setValidationTimeout(250);

        try (HikariDataSource pool = new HikariDataSource(configuration)) {
            PostgresSessionStore store = new PostgresSessionStore(pool, "tenant");
            SessionId sessionId = SessionId.of("pool-exhaustion");
            store.append(sessionId, 0, List.of(entry(1, "one"))).toCompletableFuture().join();

            try (Connection held = pool.getConnection()) {
                assertThat(held.isClosed()).isFalse();
                long started = System.nanoTime();
                Throwable failure =
                        Assertions.catchThrowable(() -> PostgresSessionTestPages.load(store,
                        sessionId));
                Duration waited = Duration.ofNanos(System.nanoTime() - started);

                assertThat(failure).hasCauseInstanceOf(PostgresSessionStoreException.class);
                assertThat(((PostgresSessionStoreException) failure.getCause()).code()).isEqualTo(
                        "session.storage-failed");
                assertThat(waited).isLessThan(Duration.ofSeconds(2));
                assertThat(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()).isZero();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
            }

            SessionPage recovered = PostgresSessionTestPages.load(store, sessionId);
            assertThat(recovered.head().version()).isEqualTo(1);
            assertThat(store
                .append(sessionId, 1, List.of(entry(2, "two")))
                .toCompletableFuture()
                .join()
                .head()
                .version())
                .isEqualTo(2);
        }
    }

    private Object appendAfterBarrier(PostgresSessionStore store, SessionId sessionId, SessionEntry entry,
            CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        start.await(2, TimeUnit.SECONDS);
        try {
            return store.append(sessionId, 0, List.of(entry)).toCompletableFuture().get();
        } catch (ExecutionException failure) {
            return failure.getCause();
        }
    }

    private long rowCount(String table, SessionId sessionId) {
        String sql = "SELECT count(*) FROM " + table + " WHERE namespace_key = ? AND session_key = ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setBytes(1, exactKey("tenant"));
            statement.setBytes(2, exactKey(sessionId.value()));
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getLong(1);
            }
        } catch (SQLException failure) {
            throw new AssertionError(failure);
        }
    }

    private long storedPayloadBytes(SessionId sessionId) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT payload_bytes FROM compileflow_agent_session WHERE namespace_key = ? AND session_key = ?")) {
            statement.setBytes(1, exactKey("tenant"));
            statement.setBytes(2, exactKey(sessionId.value()));
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                long bytes = result.getLong(1);
                assertThat(result.next()).isFalse();
                return bytes;
            }
        } catch (SQLException failure) {
            throw new AssertionError(failure);
        }
    }

    private FluentConfiguration flywayConfiguration() {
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

    private static byte[] exactKey(String value) {
        byte[] bytes = new byte[value.length() * 2];
        for (int i = 0; i < value.length(); i++) {
            bytes[2 * i] = (byte) (value.charAt(i) >>> 8);
            bytes[2 * i + 1] = (byte) value.charAt(i);
        }
        return bytes;
    }

    private static SessionEntry entry(long sequence, String text) {
        return new SessionEntry(sequence, RunId.of("run-" + sequence),
                AgentMessage.user(MessageId.of("message-" + sequence), text), PRECISE_TIME.plusNanos(sequence), Map.of());
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required system property: " + name);
        }
        return value;
    }

    private static void requireDedicatedDatabase(DataSource dataSource, String expected) {
        if (expected.equals("postgres") || expected.startsWith("template")) {
            throw new IllegalArgumentException("PostgreSQL integration refuses a system database: " + expected);
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT current_database()");
                ResultSet result = statement.executeQuery()) {
            if (!result.next() || !expected.equals(result.getString(1)) || result.next()) {
                throw new IllegalStateException("Connected database does not match dedicated target");
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot verify dedicated PostgreSQL target", failure);
        }
    }

    private static final class CommitResponseLossDataSource extends DelegatingDataSource {
        private CommitResponseLossDataSource(DataSource delegate) {
            super(delegate);
        }

        @Override
        protected Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     arguments
                                                                                                                             ) -> {
                try {
                    Object result = method.invoke(connection, arguments);
                    if (method.getName().equals("commit") && method.getParameterCount() == 0) {
                        throw new SQLException("Injected response loss after commit");
                    }
                    return result;
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }
    }

    private static final class TerminateBeforeCommitDataSource extends DelegatingDataSource {
        private TerminateBeforeCommitDataSource(DataSource delegate) {
            super(delegate);
        }

        @Override
        protected Connection wrap(Connection connection) throws SQLException {
            int backendPid;
            try (PreparedStatement statement = connection.prepareStatement("SELECT pg_backend_pid()");
                    ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                backendPid = result.getInt(1);
            }
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     arguments
                                                                                                                             ) -> {
                if (method.getName().equals("commit") && method.getParameterCount() == 0) {
                    terminateBackend(backendPid);
                }
                try {
                    return method.invoke(connection, arguments);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }

        private void terminateBackend(int backendPid) throws SQLException {
            try (Connection killer = delegate.getConnection();
                    PreparedStatement statement = killer.prepareStatement("SELECT pg_terminate_backend(?)")) {
                statement.setInt(1, backendPid);
                try (ResultSet result = statement.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getBoolean(1)).isTrue();
                }
            }
        }
    }

    private static final class PausedEntriesReadDataSource extends DelegatingDataSource {
        private final CountDownLatch entriesRead = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        private PausedEntriesReadDataSource(DataSource delegate) {
            super(delegate);
        }

        @Override
        protected Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     arguments
                                                                                                                             ) -> {
                try {
                    Object result = method.invoke(connection, arguments);
                    if (method.getName().equals("prepareStatement") && arguments != null && arguments.length > 0
                            && arguments[0] instanceof String sql && sql.contains("compileflow_agent_session_entry")) {
                        return pauseBeforeQuery((PreparedStatement) result);
                    }
                    return result;
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }

        private PreparedStatement pauseBeforeQuery(PreparedStatement statement) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (
                                                                                                                                                          proxy,
                                                                                                                                                          method,
                                                                                                                                                          arguments
                                                                                                                                                  ) -> {
                if (method.getName().equals("executeQuery") && method.getParameterCount() == 0) {
                    entriesRead.countDown();
                    try {
                        if (!resume.await(2, TimeUnit.SECONDS)) {
                            throw new SQLException("Timed out waiting to resume read");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new SQLException("Interrupted while pausing read", interrupted);
                    }
                }
                try {
                    return method.invoke(statement, arguments);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }

        private boolean awaitEntriesRead() throws InterruptedException {
            return entriesRead.await(2, TimeUnit.SECONDS);
        }

        private void resumeEntriesRead() {
            resume.countDown();
        }
    }

    private static final class RecordingStatementsDataSource extends DelegatingDataSource {
        private final List<String> statements = Collections.synchronizedList(new ArrayList<>());

        private RecordingStatementsDataSource(DataSource delegate) {
            super(delegate);
        }

        @Override
        protected Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                     proxy,
                                                                                                                                     method,
                                                                                                                                     arguments
                                                                                                                             ) -> {
                if (method.getName().equals("prepareStatement") && arguments != null && arguments.length > 0
                        && arguments[0] instanceof String sql) {
                    statements.add(sql);
                }
                try {
                    return method.invoke(connection, arguments);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }

        private List<String> statements() {
            return List.copyOf(statements);
        }
    }

    private abstract static class DelegatingDataSource implements DataSource {
        protected final DataSource delegate;

        private DelegatingDataSource(DataSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public final Connection getConnection() throws SQLException {
            Connection connection = delegate.getConnection();
            try {
                return wrap(connection);
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.close();
                } catch (Throwable cleanup) {
                    if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
                throw failure;
            }
        }

        protected abstract Connection wrap(Connection connection) throws SQLException;

        @Override
        public final Connection getConnection(String username, String password) throws SQLException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public final PrintWriter getLogWriter() throws SQLException {
            return delegate.getLogWriter();
        }

        @Override
        public final void setLogWriter(PrintWriter out) throws SQLException {
            delegate.setLogWriter(out);
        }

        @Override
        public final void setLoginTimeout(int seconds) throws SQLException {
            delegate.setLoginTimeout(seconds);
        }

        @Override
        public final int getLoginTimeout() throws SQLException {
            return delegate.getLoginTimeout();
        }

        @Override
        public final Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }

        @Override
        public final <T> T unwrap(Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public final boolean isWrapperFor(Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }
}
