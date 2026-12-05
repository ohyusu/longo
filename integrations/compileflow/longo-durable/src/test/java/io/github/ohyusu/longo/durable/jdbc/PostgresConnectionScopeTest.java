package io.github.ohyusu.longo.durable.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PostgresConnectionScopeTest {
    @Test
    void committedWorkRestoresTheBorrowedSessionBeforePoolReturn() throws Exception {
        Fixture fixture = new Fixture();

        assertEquals("saved", fixture.transaction(connection -> fixture.write()));

        assertEquals(1, fixture.committedWrites);
        assertEquals(37, fixture.durabilityTimeout);
        assertEquals(0, fixture.pendingWrites);
        assertTrue(fixture.autoCommit);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "commit", "restore", "close"), fixture.events);
    }

    @Test
    void knownRollbackRestoresTheSessionAndPreservesTheWorkFailure() {
        Fixture fixture = new Fixture();
        SQLException workFailure = new SQLException("business write failed");

        SQLException failure = assertThrows(SQLException.class, () -> fixture.transaction(connection -> {
            fixture.write();
            throw workFailure;
        }));

        assertSame(workFailure, failure);
        assertEquals(0, fixture.committedWrites);
        assertEquals(0, fixture.pendingWrites);
        assertTrue(fixture.autoCommit);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "rollback", "restore", "close"), fixture.events);
    }

    @Test
    void applicationErrorAlsoRollsBackWithoutReplacingThePrimaryFailure() {
        Fixture fixture = new Fixture();
        AssertionError workFailure = new AssertionError("application invariant failed");

        AssertionError failure = assertThrows(AssertionError.class, () -> fixture.transaction(connection -> {
            fixture.write();
            throw workFailure;
        }));

        assertSame(workFailure, failure);
        assertEquals(0, fixture.committedWrites);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "rollback", "restore", "close"), fixture.events);
    }

    @Test
    void lostCommitAcknowledgementRemainsUncertainAfterSuccessfulRollback() throws Exception {
        Fixture fixture = new Fixture();
        fixture.commitFailure = new SQLException("commit acknowledgement lost");
        fixture.commitBeforeFailure = true;

        try (var scope = new PostgresConnectionScope(fixture.connection)) {
            SQLException failure = assertThrows(SQLException.class,
                    () -> scope.inTransaction(37, connection -> fixture.write()));
            assertSame(fixture.commitFailure, failure);
            scope.restoreSession(connection -> {
                fixture.events.add("outer-session-reset");
                return null;
            }, failure);
        }

        assertEquals(1, fixture.committedWrites);
        assertEquals(1, fixture.workCalls);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "commit", "rollback", "abort", "close"), fixture.events);
    }

    @Test
    void unknownCommitAndFailedAbortNeverReturnTheHandleToThePool() throws Exception {
        Fixture fixture = new Fixture();
        fixture.commitFailure = new SQLException("commit outcome unknown");
        fixture.abortFailure = new SQLException("termination unconfirmed");

        try (var scope = new PostgresConnectionScope(fixture.connection)) {
            SQLException failure = assertThrows(SQLException.class,
                    () -> scope.inTransaction(37, connection -> fixture.write()));
            assertSame(fixture.commitFailure, failure);
            assertArrayEquals(new Throwable[] {fixture.abortFailure}, failure.getSuppressed());
            scope.restoreSession(connection -> {
                fixture.events.add("outer-session-reset");
                return null;
            }, failure);
        }

        assertEquals(1, fixture.workCalls);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "commit", "rollback", "abort"), fixture.events);
    }

    @Test
    void failedRollbackRequiresPhysicalAbortBeforeClosing() {
        Fixture fixture = new Fixture();
        SQLException workFailure = new SQLException("work failed");
        fixture.rollbackFailure = new SQLException("rollback unconfirmed");

        SQLException failure = assertThrows(SQLException.class, () -> fixture.transaction(connection -> {
            fixture.write();
            throw workFailure;
        }));

        assertSame(workFailure, failure);
        assertArrayEquals(new Throwable[] {fixture.rollbackFailure}, failure.getSuppressed());
        assertEquals(0, fixture.committedWrites);
        assertEquals(0, fixture.pendingWrites);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "rollback", "abort", "close"), fixture.events);
    }

    @Test
    void failedRollbackAndFailedAbortQuarantineTheActiveTransaction() {
        Fixture fixture = new Fixture();
        SQLException workFailure = new SQLException("work failed");
        fixture.rollbackFailure = new SQLException("rollback unconfirmed");
        fixture.abortFailure = new SQLException("termination unconfirmed");

        SQLException failure = assertThrows(SQLException.class, () -> fixture.transaction(connection -> {
            fixture.write();
            throw workFailure;
        }));

        assertSame(workFailure, failure);
        assertArrayEquals(new Throwable[] {fixture.rollbackFailure, fixture.abortFailure}, failure.getSuppressed());
        assertEquals(0, fixture.committedWrites);
        assertEquals(1, fixture.pendingWrites);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "rollback", "abort"), fixture.events);
    }

    @Test
    void failedAutoCommitRestoreAfterCommitDiscardsWithoutReplayingTheWork() {
        Fixture fixture = new Fixture();
        fixture.restoreFailure = new SQLException("session reset failed");

        SQLException failure = assertThrows(SQLException.class,
                () -> fixture.transaction(connection -> fixture.write()));

        assertSame(fixture.restoreFailure, failure);
        assertEquals(1, fixture.committedWrites);
        assertEquals(1, fixture.workCalls);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "commit", "restore", "abort", "close"), fixture.events);
    }

    @Test
    void failedRestorePreservesPrimaryAndQuarantinesWhenAbortAlsoFails() {
        Fixture fixture = new Fixture();
        SQLException workFailure = new SQLException("work failed");
        fixture.restoreFailure = new SQLException("session reset failed");
        fixture.abortFailure = new SQLException("termination unconfirmed");

        SQLException failure = assertThrows(SQLException.class, () -> fixture.transaction(connection -> {
            fixture.write();
            throw workFailure;
        }));

        assertSame(workFailure, failure);
        assertArrayEquals(new Throwable[] {fixture.restoreFailure}, failure.getSuppressed());
        assertArrayEquals(new Throwable[] {fixture.abortFailure}, fixture.restoreFailure.getSuppressed());
        assertEquals(0, fixture.committedWrites);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "rollback", "restore", "abort"), fixture.events);
    }

    @Test
    void callerSessionRestoreFailureDoesNotReplaceItsOriginalFailure() throws Exception {
        Fixture fixture = new Fixture();
        SQLException workFailure = new SQLException("work failed");
        SQLException resetFailure = new SQLException("isolation reset failed");

        try (var scope = new PostgresConnectionScope(fixture.connection)) {
            SQLException failure = assertThrows(SQLException.class, () -> scope.inTransaction(37, connection -> {
                fixture.write();
                throw workFailure;
            }));
            scope.restoreSession(connection -> {
                fixture.events.add("outer-session-reset");
                throw resetFailure;
            }, failure);
            assertSame(workFailure, failure);
            assertArrayEquals(new Throwable[] {resetFailure}, failure.getSuppressed());
        }

        assertEquals(List.of("inspect", "begin", "inspect", "durability", "work", "rollback", "restore", "outer-session-reset", "abort", "close"),
                fixture.events);
    }

    @Test
    void durabilitySetupFailurePreventsWorkAndRestoresTheBorrowedSession() {
        Fixture fixture = new Fixture();
        fixture.durabilityFailure = new SQLException("durable commit unavailable");

        SQLException failure = assertThrows(SQLException.class,
                () -> fixture.transaction(connection -> fixture.write()));

        assertSame(fixture.durabilityFailure, failure);
        assertEquals(0, fixture.workCalls);
        assertEquals(0, fixture.committedWrites);
        assertTrue(fixture.autoCommit);
        assertEquals(List.of("inspect", "begin", "inspect", "durability", "rollback", "restore", "close"),
                fixture.events);
    }

    @Test
    void durabilityFloorRejectsAutoCommitBeforeIssuingTransactionLocalSql() {
        Fixture fixture = new Fixture();

        assertThrows(SQLException.class, () -> PostgresConnectionScope.requireDurableCommit(fixture.connection, 37));

        assertEquals(List.of("inspect"), fixture.events);
        assertEquals(0, fixture.workCalls);
        assertTrue(fixture.autoCommit);
    }

    @Test
    void durabilityFloorRejectsAnUnboundedTimeoutBeforeUsingTheConnection() {
        for (int invalid : new int[] {-1, 0, 301}) {
            Fixture fixture = new Fixture();
            assertThrows(IllegalArgumentException.class,
                    () -> PostgresConnectionScope.requireDurableCommit(fixture.connection, invalid));
            assertTrue(fixture.events.isEmpty());
        }
    }


    @Test
    void preflightRejectsActiveOrUnreadableTransactionsBeforePoolReturn() {
        for (boolean unreadable : List.of(false, true)) {
            Fixture fixture = new Fixture();
            fixture.autoCommit = false;
            fixture.pendingWrites = 1; // A borrowed transaction, never this owner's work.
            if (unreadable) fixture.inspectionFailure = new SQLException("transaction state unavailable");

            SQLException failure = assertThrows(SQLException.class,
                    () -> fixture.transaction(connection -> fixture.write()));

            if (unreadable) assertSame(fixture.inspectionFailure, failure);
            else assertEquals("Agent-owned transaction requires an idle auto-commit connection", failure.getMessage());
            assertEquals(0, fixture.workCalls);
            assertEquals(0, fixture.committedWrites);
            assertEquals(0, fixture.pendingWrites);
            assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        }
    }

    @Test
    void failedPreflightAbortQuarantinesBothActiveAndUnreadableTransactions() {
        for (boolean unreadable : List.of(false, true)) {
            Fixture fixture = new Fixture();
            fixture.autoCommit = false;
            fixture.pendingWrites = 1;
            fixture.abortFailure = new SQLException("termination unconfirmed");
            if (unreadable) fixture.inspectionFailure = new SQLException("transaction state unavailable");

            SQLException failure = assertThrows(SQLException.class,
                    () -> fixture.transaction(connection -> fixture.write()));

            if (unreadable) assertSame(fixture.inspectionFailure, failure);
            else assertEquals("Agent-owned transaction requires an idle auto-commit connection", failure.getMessage());
            assertArrayEquals(new Throwable[] {fixture.abortFailure}, failure.getSuppressed());
            assertEquals(0, fixture.workCalls);
            assertEquals(0, fixture.committedWrites);
            assertEquals(1, fixture.pendingWrites);
            assertEquals(List.of("inspect", "abort"), fixture.events);
        }
    }

    private static final class Fixture {
        private final List<String> events = new ArrayList<>();
        private boolean autoCommit = true;
        private int pendingWrites;
        private int committedWrites;
        private int workCalls;
        private int durabilityTimeout;
        private boolean commitBeforeFailure;
        private SQLException commitFailure;
        private SQLException rollbackFailure;
        private SQLException restoreFailure;
        private SQLException abortFailure;
        private SQLException durabilityFailure;
        private SQLException inspectionFailure;

        private final Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (instance, method, args) -> switch (method.getName()) {
                    case "getAutoCommit" -> {
                        events.add("inspect");
                        if (inspectionFailure != null) throw inspectionFailure;
                        yield autoCommit;
                    }
                    case "setAutoCommit" -> {
                        boolean requested = (boolean) args[0];
                        events.add(requested ? "restore" : "begin");
                        if (requested && restoreFailure != null) throw restoreFailure;
                        if (requested && pendingWrites != 0) {
                            throw new AssertionError("Session reset must not implicitly commit unresolved writes");
                        }
                        autoCommit = requested;
                        yield null;
                    }
                    case "prepareStatement" -> (PreparedStatement) Proxy.newProxyInstance(
                            PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class},
                            (statement, called, parameters) -> switch (called.getName()) {
                                case "setQueryTimeout" -> {
                                    durabilityTimeout = (int) parameters[0];
                                    yield null;
                                }
                                case "close" -> null;
                                case "execute" -> {
                                    events.add("durability");
                                    if (durabilityFailure != null) throw durabilityFailure;
                                    yield true;
                                }
                                default -> throw new AssertionError("Unexpected statement call: " + called.getName());
                            });
                    case "commit" -> {
                        events.add("commit");
                        if (commitFailure == null || commitBeforeFailure) {
                            committedWrites += pendingWrites;
                            pendingWrites = 0;
                        }
                        if (commitFailure != null) throw commitFailure;
                        yield null;
                    }
                    case "rollback" -> {
                        events.add("rollback");
                        if (rollbackFailure != null) throw rollbackFailure;
                        pendingWrites = 0;
                        yield null;
                    }
                    case "abort" -> {
                        events.add("abort");
                        if (abortFailure != null) throw abortFailure;
                        pendingWrites = 0;
                        yield null;
                    }
                    case "close" -> {
                        events.add("close");
                        if (pendingWrites != 0) {
                            throw new AssertionError("Unresolved transaction returned to pool");
                        }
                        yield null;
                    }
                    default -> throw new AssertionError("Unexpected Connection call: " + method.getName());
                });

        private String write() {
            events.add("work");
            workCalls++;
            pendingWrites++;
            return "saved";
        }

        private <T> T transaction(PostgresConnectionScope.SqlWork<T> work) throws SQLException {
            try (var scope = new PostgresConnectionScope(connection)) {
                return scope.inTransaction(37, work);
            }
        }
    }
}
