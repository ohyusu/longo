package io.github.ohyusu.longo.session.postgres;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

class PostgresSessionAdmissionTest {
    private static final SessionId SESSION = SessionId.of("admission-session");

    @ParameterizedTest
    @EnumSource(Operation.class)
    void rejectsAnIncomingTransactionWithoutCommittingItOnPoolReturn(Operation operation) {
        var source = new ConnectionSource(false, null);
        var store = new PostgresSessionStore(source.dataSource, "admission");
        CompletionException failure = assertThrows(CompletionException.class,
                () -> operation.invoke(store).toCompletableFuture().join());
        assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
        assertEquals(List.of("getAutoCommit", "abort", "close"), source.calls);
        assertFalse(source.committed);
        assertTrue(source.aborted);
        assertEquals(1, source.acquisitions);
    }

    @Test
    void failedOwnershipInspectionAbortsBeforeReleasingTheAcquiredLease() {
        var source = new ConnectionSource(true, new SQLException("private connection detail"));
        var store = new PostgresSessionStore(source.dataSource, "admission");
        CompletionException failure = assertThrows(CompletionException.class,
                () -> store.head(SESSION).toCompletableFuture().join());
        var classified = assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
        assertNull(classified.getCause());
        assertFalse(classified.getMessage().contains("private connection detail"));
        assertEquals(List.of("getAutoCommit", "abort", "close"), source.calls);
        assertFalse(source.committed);
        assertTrue(source.aborted);
    }

    @Test
    void failureAfterStartingAnOwnedTransactionStillRollsItBack() {
        var source = new ConnectionSource(true, null);
        var store = new PostgresSessionStore(source.dataSource, "admission");
        CompletionException failure = assertThrows(CompletionException.class,
                () -> store.head(SESSION).toCompletableFuture().join());
        assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
        assertEquals(List.of("getAutoCommit", "setAutoCommit", "setTransactionIsolation", "rollback", "close"),
                source.calls);
    }

    @Test
    void rejectsAnOversizeBatchBeforeMaterializingItsElementsOrOpeningAConnection() {
        var source = new ConnectionSource(true, null);
        var store = new PostgresSessionStore(source.dataSource, "admission", 4096, 2);
        var reads = new AtomicInteger();
        List<SessionEntry> entries = new AbstractList<>() {
            public SessionEntry get(int index) {
                if (index < 0 || index >= size()) throw new IndexOutOfBoundsException(index);
                reads.incrementAndGet();
                return entry(index + 1);
            }
            public int size() { return 3; }
        };
        CompletionException failure = assertThrows(CompletionException.class,
                () -> store.append(SESSION, 0, entries).toCompletableFuture().join());
        var rejected = assertInstanceOf(SessionAppendRejectedException.class, failure.getCause());
        assertEquals("session.too-many-entries", rejected.reasonCode());
        assertEquals(0, reads.get(), "the count bound must precede materialization");
        assertEquals(0, source.acquisitions);
        assertTrue(source.calls.isEmpty());
    }

    @Test
    void failedAbortQuarantinesPendingIncomingWorkWithoutLeakingCleanupDetails() {
        for (Throwable abortFailure : List.of(new SQLException("private abort detail"),
                new IllegalStateException("private abort detail"), new AssertionError("private abort detail"))) {
            var source = new ConnectionSource(false, null);
            source.abortFailure = abortFailure;
            var store = new PostgresSessionStore(source.dataSource, "admission");
            CompletionException failure = assertThrows(CompletionException.class,
                    () -> store.head(SESSION).toCompletableFuture().join());
            var classified = assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
            assertEquals("session.connection-state-invalid", classified.code());
            assertNull(classified.getCause());
            assertEquals(0, classified.getSuppressed().length);
            assertFalse(classified.toString().contains("private"));
            assertEquals(List.of("getAutoCommit", "abort"), source.calls);
            assertTrue(source.pending);
            assertFalse(source.committed);
            assertFalse(source.closed);
        }
    }

    @Test
    void unreadableLoanIsQuarantinedWhenPhysicalAbortCannotBeConfirmed() {
        var source = new ConnectionSource(false, new SQLException("private state detail"));
        source.abortFailure = new SQLException("private abort detail");
        var store = new PostgresSessionStore(source.dataSource, "admission");
        CompletionException failure = assertThrows(CompletionException.class,
                () -> store.head(SESSION).toCompletableFuture().join());
        var classified = assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
        assertEquals("session.storage-failed", classified.code());
        assertNull(classified.getCause());
        assertEquals(0, classified.getSuppressed().length);
        assertEquals(List.of("getAutoCommit", "abort"), source.calls);
        assertTrue(source.pending);
        assertFalse(source.committed);
        assertFalse(source.closed);
    }

    @Test
    void failedBeginTransitionAbortsBeforeReturningTheLoan() {
        var source = new ConnectionSource(true, null);
        source.transitionFailure = new SQLException("private begin acknowledgement detail");
        var store = new PostgresSessionStore(source.dataSource, "admission");
        CompletionException failure = assertThrows(CompletionException.class,
                () -> store.head(SESSION).toCompletableFuture().join());
        assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
        assertEquals(List.of("getAutoCommit", "setAutoCommit", "abort", "close"), source.calls);
        assertFalse(source.committed);
        assertTrue(source.aborted);
    }

    @Test
    void failedOwnedRollbackRequiresPhysicalAbortBeforePoolReturn() {
        for (Throwable rollbackFailure : List.of(new SQLException("private rollback detail"),
                new IllegalStateException("private rollback detail"), new AssertionError("private rollback detail"))) {
            var source = new ConnectionSource(true, null);
            source.rollbackFailure = rollbackFailure;
            var store = new PostgresSessionStore(source.dataSource, "admission");
            CompletionException failure = assertThrows(CompletionException.class,
                    () -> store.head(SESSION).toCompletableFuture().join());
            var classified = assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
            assertEquals("session.rollback-uncertain", classified.code());
            assertNull(classified.getCause());
            assertEquals(0, classified.getSuppressed().length);
            assertFalse(classified.toString().contains("private"));
            assertEquals(List.of("getAutoCommit", "setAutoCommit", "setTransactionIsolation", "rollback", "abort", "close"),
                    source.calls);
            assertFalse(source.committed);
        }
    }

    @Test
    void fatalInspectionFailureRemainsTheOriginalFailureWhenAbortAlsoFails() {
        AssertionError original = new AssertionError("original inspection error");
        var source = new ConnectionSource(false, original);
        source.abortFailure = original;
        var store = new PostgresSessionStore(source.dataSource, "admission");
        assertSame(original, assertThrows(AssertionError.class, () -> store.head(SESSION)));
        assertEquals(0, original.getSuppressed().length);
        assertEquals(List.of("getAutoCommit", "abort"), source.calls);
        assertFalse(source.closed);
        assertFalse(source.committed);
    }

    @Test
    void cleanupFailureAfterConfirmedAbortDoesNotReplaceTheRejection() {
        for (Throwable closeFailure : List.of(new SQLException("private pool close detail"),
                new IllegalStateException("private pool close detail"), new AssertionError("private pool close detail"))) {
            var source = new ConnectionSource(false, null);
            source.closeFailure = closeFailure;
            var store = new PostgresSessionStore(source.dataSource, "admission");
            CompletionException failure = assertThrows(CompletionException.class,
                    () -> store.head(SESSION).toCompletableFuture().join());
            var classified = assertInstanceOf(PostgresSessionStoreException.class, failure.getCause());
            assertEquals("session.connection-state-invalid", classified.code());
            assertNull(classified.getCause());
            assertEquals(0, classified.getSuppressed().length);
            assertFalse(classified.toString().contains("private"));
            assertEquals(List.of("getAutoCommit", "abort", "close"), source.calls);
            assertFalse(source.committed);
        }
    }

    private static SessionEntry entry(int sequence) {
        return new SessionEntry(sequence, RunId.of("run"),
                AgentMessage.user(MessageId.of("message-" + sequence), "input"),
                Instant.parse("2026-11-18T00:00:00Z"), Map.of());
    }

    private enum Operation {
        HEAD, PAGE, EMPTY_APPEND, APPEND;

        CompletionStage<?> invoke(PostgresSessionStore store) {
            return switch (this) {
                case HEAD -> store.head(SESSION);
                case PAGE -> store.page(SessionCursor.start(SESSION), 1);
                case EMPTY_APPEND -> store.append(SESSION, 0, List.of());
                case APPEND -> store.append(SESSION, 0, List.of(entry(1)));
            };
        }
    }

    /** Models a pool whose return resets auto-commit without rolling back pending work. */
    private static final class ConnectionSource {
        private final List<String> calls = new ArrayList<>();
        private final DataSource dataSource;
        private int acquisitions;
        private boolean autoCommit;
        private boolean pending;
        private boolean committed;
        private boolean aborted;
        private boolean closed;
        private Throwable abortFailure;
        private Throwable transitionFailure;
        private Throwable rollbackFailure;
        private Throwable closeFailure;

        private ConnectionSource(boolean autoCommit, Throwable inspectionFailure) {
            this.autoCommit = autoCommit;
            this.pending = !autoCommit;
            Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, arguments) -> {
                        calls.add(method.getName());
                        return switch (method.getName()) {
                            case "getAutoCommit" -> {
                                if (inspectionFailure != null) throw inspectionFailure;
                                yield this.autoCommit;
                            }
                            case "setAutoCommit" -> {
                                assertEquals(Boolean.FALSE, arguments[0]);
                                this.autoCommit = false;
                                if (transitionFailure != null) throw transitionFailure;
                                yield null;
                            }
                            case "setTransactionIsolation" ->
                                throw new SQLException("private isolation configuration detail");
                            case "rollback" -> {
                                if (rollbackFailure != null) throw rollbackFailure;
                                pending = false;
                                yield null;
                            }
                            case "abort" -> {
                                if (abortFailure != null) throw abortFailure;
                                aborted = true;
                                pending = false;
                                yield null;
                            }
                            case "close" -> {
                                if (!aborted && !this.autoCommit) {
                                    committed |= pending;
                                    pending = false;
                                    this.autoCommit = true;
                                }
                                closed = true;
                                if (closeFailure != null) throw closeFailure;
                                yield null;
                            }
                            default -> throw new AssertionError("unexpected JDBC call: " + method.getName());
                        };
                    });
            dataSource = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[] {DataSource.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("getConnection")
                                && (arguments == null || arguments.length == 0)) {
                            acquisitions++;
                            return connection;
                        }
                        throw new AssertionError("unexpected DataSource call: " + method.getName());
                    });
        }
    }
}
