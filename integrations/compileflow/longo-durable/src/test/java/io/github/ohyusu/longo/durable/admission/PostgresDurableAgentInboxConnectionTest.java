package io.github.ohyusu.longo.durable.admission;

import java.lang.reflect.InvocationHandler;
import io.github.ohyusu.longo.api.identity.RunId;
import javax.crypto.spec.SecretKeySpec;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostgresDurableAgentInboxConnectionTest {
    @Test
    void invalidatesConnectionBeforeReturningItWhenAutoCommitInspectionFails() {
        SQLException inspection = new SQLException("inspection unavailable");
        Fixture fixture = new Fixture(true, inspection, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::pendingApprovals);

        assertSame(inspection, failure.getCause());
        assertEquals(List.of("abort", "close"), fixture.lifecycle);
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void preservesInspectionFailureAndSuppressesCloseFailure() {
        SQLException inspection = new SQLException("inspection unavailable");
        SQLException cleanup = new SQLException("close unavailable");
        Fixture fixture = new Fixture(true, inspection, cleanup);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::pendingApprovals);

        assertSame(inspection, failure.getCause());
        assertArrayEquals(new Throwable[] {cleanup}, inspection.getSuppressed());
        assertEquals(List.of("abort", "close"), fixture.lifecycle);
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void preservesNonAutoCommitRejectionWhenClosingAlsoFails() {
        SQLException cleanup = new SQLException("close unavailable");
        Fixture fixture = new Fixture(false, null, cleanup);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::pendingApprovals);

        assertInstanceOf(SQLException.class, failure.getCause());
        assertEquals("Inbox requires auto-commit connections", failure.getCause().getMessage());
        assertArrayEquals(new Throwable[] {cleanup}, failure.getCause().getSuppressed());
        assertEquals(List.of("abort", "close"), fixture.lifecycle);
        assertEquals(0, fixture.poolResetCommits);
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void successfulPendingReadStillClosesItsOwnedJdbcResources() {
        Fixture fixture = new Fixture(true, null, null);

        assertEquals(List.of(), fixture.pendingApprovals());

        assertEquals(1, fixture.prepares);
        assertEquals(List.of("close"), fixture.lifecycle);
        assertEquals(1, fixture.resultCloses);
        assertEquals(1, fixture.statementCloses);
        assertEquals(1, fixture.connectionCloses);
    }

    @Test
    void poolResetCannotCommitAnUnadmittedBorrowedTransaction() {
        Fixture fixture = new Fixture(false, null, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::pendingApprovals);

        assertEquals("Inbox requires auto-commit connections", failure.getCause().getMessage());
        assertEquals(List.of("abort", "close"), fixture.lifecycle);
        assertEquals(0, fixture.poolResetCommits);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void inspectionFailureDoesNotReturnConnectionWhenInvalidationFails() {
        SQLException inspection = new SQLException("inspection unavailable");
        SQLException invalidation = new SQLException("abort unavailable");
        Fixture fixture = new Fixture(true, inspection, null);
        fixture.abortFailure = invalidation;

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::pendingApprovals);

        assertSame(inspection, failure.getCause());
        assertArrayEquals(new Throwable[] {invalidation}, inspection.getSuppressed());
        assertEquals(List.of("abort"), fixture.lifecycle);
        assertEquals(0, fixture.connectionCloses);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void activeBorrowedTransactionDoesNotReturnToPoolWhenInvalidationFails() {
        SQLException invalidation = new SQLException("abort unavailable");
        Fixture fixture = new Fixture(false, null, null);
        fixture.abortFailure = invalidation;

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::pendingApprovals);

        assertEquals("Inbox requires auto-commit connections", failure.getCause().getMessage());
        assertArrayEquals(new Throwable[] {invalidation}, failure.getCause().getSuppressed());
        assertEquals(List.of("abort"), fixture.lifecycle);
        assertEquals(0, fixture.connectionCloses);
        assertEquals(0, fixture.poolResetCommits);
        assertEquals(0, fixture.prepares);
    }

    private static final class Fixture {
        private final boolean autoCommit;
        private final SQLException inspectionFailure;
        private final SQLException closeFailure;
        private final List<String> lifecycle = new java.util.ArrayList<>();
        private SQLException abortFailure;
        private boolean discarded;
        private int poolResetCommits;
        private int prepares;
        private int connectionCloses;
        private int statementCloses;
        private int resultCloses;

        private Fixture(boolean autoCommit, SQLException inspectionFailure, SQLException closeFailure) {
            this.autoCommit = autoCommit;
            this.inspectionFailure = inspectionFailure;
            this.closeFailure = closeFailure;
        }

        private List<PostgresDurableAgentInbox.PendingApproval> pendingApprovals() {
            ResultSet result = proxy(ResultSet.class, (instance, method, args) -> switch (method.getName()) {
                case "next" -> false;
                case "close" -> { resultCloses++; yield null; }
                default -> throw new AssertionError("Unexpected ResultSet call: " + method.getName());
            });
            PreparedStatement statement = proxy(PreparedStatement.class, (instance, method, args) -> switch (method.getName()) {
                case "setQueryTimeout", "setString" -> null;
                case "executeQuery" -> result;
                case "close" -> { statementCloses++; yield null; }
                default -> throw new AssertionError("Unexpected statement call: " + method.getName());
            });
            Connection connection = proxy(Connection.class, (instance, method, args) -> switch (method.getName()) {
                case "getAutoCommit" -> {
                    if (inspectionFailure != null) throw inspectionFailure;
                    yield autoCommit;
                }
                case "prepareStatement" -> { prepares++; yield statement; }
                case "abort" -> {
                    lifecycle.add("abort");
                    if (abortFailure != null) throw abortFailure;
                    discarded = true;
                    yield null;
                }
                case "close" -> {
                    lifecycle.add("close");
                    connectionCloses++;
                    // A pool may restore auto-commit on return; that can commit an active transaction.
                    if (!discarded && !autoCommit) poolResetCommits++;
                    if (closeFailure != null) throw closeFailure;
                    yield null;
                }
                default -> throw new AssertionError("Unexpected connection call: " + method.getName());
            });
            DataSource source = proxy(DataSource.class, (instance, method, args) -> {
                if (method.getName().equals("getConnection")) return connection;
                throw new AssertionError("Unexpected DataSource call: " + method.getName());
            });
            return new PostgresDurableAgentInbox(source, "tenant", new SecretKeySpec(new byte[32], "AES"))
                    .pending(RunId.of("run"));
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
        }
    }
}
