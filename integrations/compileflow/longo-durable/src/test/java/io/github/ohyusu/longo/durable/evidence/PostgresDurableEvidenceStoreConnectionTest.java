package io.github.ohyusu.longo.durable.evidence;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostgresDurableEvidenceStoreConnectionTest {
    private static final String REQUEST = "a".repeat(64);

    @Test
    void abortsBeforeClosingWhenAutoCommitInspectionFails() {
        SQLException inspection = new SQLException("inspection unavailable");
        Fixture fixture = new Fixture(true, inspection, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readReceipt);

        assertSame(inspection, failure.getCause());
        assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        assertEquals(1, fixture.connectionAborts);
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, fixture.poolCommitSideEffects);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void preservesInspectionFailureAndSuppressesCloseFailure() {
        SQLException inspection = new SQLException("inspection unavailable");
        SQLException cleanup = new SQLException("close unavailable");
        Fixture fixture = new Fixture(true, inspection, cleanup);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readReceipt);

        assertSame(inspection, failure.getCause());
        assertArrayEquals(new Throwable[] {cleanup}, inspection.getSuppressed());
        assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        assertEquals(1, fixture.connectionAborts);
        assertEquals(0, fixture.poolCommitSideEffects);
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void preservesNonAutoCommitRejectionWhenClosingAlsoFails() {
        SQLException cleanup = new SQLException("close unavailable");
        Fixture fixture = new Fixture(false, null, cleanup);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readReceipt);

        assertInstanceOf(SQLException.class, failure.getCause());
        assertEquals("Evidence storage requires auto-commit connections", failure.getCause().getMessage());
        assertArrayEquals(new Throwable[] {cleanup}, failure.getCause().getSuppressed());
        assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        assertEquals(1, fixture.connectionAborts);
        assertEquals(0, fixture.poolCommitSideEffects);
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void successfulReceiptReadStillClosesItsOwnedJdbcResources() {
        Fixture fixture = new Fixture(true, null, null);

        assertEquals(Optional.empty(), fixture.readReceipt());

        assertEquals(1, fixture.prepares);
        assertEquals(1, fixture.resultCloses);
        assertEquals(1, fixture.statementCloses);
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, fixture.connectionAborts);
        assertEquals(0, fixture.poolCommitSideEffects);
    }

    @Test
    void rejectedActiveTransactionCannotCommitWhenThePoolResetsItsHandle() {
        Fixture fixture = new Fixture(false, null, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readReceipt);

        assertEquals("Evidence storage requires auto-commit connections", failure.getCause().getMessage());
        assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        assertEquals(0, fixture.poolCommitSideEffects, "An unrelated pending mutation must not be committed by pool return");
        assertEquals(0, fixture.prepares);
    }

    @Test
    void unknownConnectionStateRemainsQuarantinedWhenAbortFails() {
        SQLException inspection = new SQLException("inspection unavailable");
        Fixture fixture = new Fixture(true, inspection, null);
        fixture.abortFailure = new SQLException("invalidation unconfirmed");

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readReceipt);

        assertSame(inspection, failure.getCause());
        assertArrayEquals(new Throwable[] {fixture.abortFailure}, inspection.getSuppressed());
        assertEquals(List.of("inspect", "abort"), fixture.events);
        assertEquals(0, fixture.connectionCloses);
        assertEquals(0, fixture.poolCommitSideEffects);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void rejectedActiveTransactionRemainsQuarantinedWhenAbortFails() {
        Fixture fixture = new Fixture(false, null, null);
        fixture.abortFailure = new SQLException("invalidation unconfirmed");

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readReceipt);

        assertEquals("Evidence storage requires auto-commit connections", failure.getCause().getMessage());
        assertArrayEquals(new Throwable[] {fixture.abortFailure}, failure.getCause().getSuppressed());
        assertEquals(List.of("inspect", "abort"), fixture.events);
        assertEquals(0, fixture.connectionCloses);
        assertEquals(0, fixture.poolCommitSideEffects);
        assertEquals(0, fixture.prepares);
    }

    private static final class Fixture {
        private final boolean autoCommit;
        private final SQLException inspectionFailure;
        private final SQLException closeFailure;
        private SQLException abortFailure;
        private final List<String> events = new ArrayList<>();
        private boolean invalidated;
        private int connectionAborts;
        private int poolCommitSideEffects;
        private int prepares;
        private int connectionCloses;
        private int statementCloses;
        private int resultCloses;

        private Fixture(boolean autoCommit, SQLException inspectionFailure, SQLException closeFailure) {
            this.autoCommit = autoCommit;
            this.inspectionFailure = inspectionFailure;
            this.closeFailure = closeFailure;
        }

        private Optional<String> readReceipt() {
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
                    events.add("inspect");
                    if (inspectionFailure != null) throw inspectionFailure;
                    yield autoCommit;
                }
                case "abort" -> {
                    events.add("abort");
                    connectionAborts++;
                    if (abortFailure != null) throw abortFailure;
                    invalidated = true;
                    yield null;
                }
                case "prepareStatement" -> { prepares++; yield statement; }
                case "close" -> {
                    events.add("close");
                    connectionCloses++;
                    // Model a pool resetting an unverified active handle to auto-commit on return.
                    // JDBC does not promise rollback for close while a transaction is unresolved.
                    if (!invalidated && (!autoCommit || inspectionFailure != null)) poolCommitSideEffects++;
                    if (closeFailure != null) throw closeFailure;
                    yield null;
                }
                default -> throw new AssertionError("Unexpected connection call: " + method.getName());
            });
            DataSource source = proxy(DataSource.class, (instance, method, args) -> {
                if (method.getName().equals("getConnection")) return connection;
                throw new AssertionError("Unexpected DataSource call: " + method.getName());
            });
            return new PostgresDurableEvidenceStore(source, "tenant", 10).receipt("run", "effect", "read", REQUEST);
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
        }
    }
}
