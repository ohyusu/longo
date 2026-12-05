package io.github.ohyusu.longo.durable.business;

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

class PostgresBusinessReceiptsConnectionTest {
    private static final BusinessOperation OPERATION =
            new BusinessOperation("scope", "resource", "business-key", "a".repeat(64));

    @Test
    void abortsAndClosesWhenAutoCommitInspectionFails() {
        SQLException inspection = new SQLException("inspection unavailable");
        Fixture fixture = new Fixture(true, inspection, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readCanonicalReceipt);

        assertSame(inspection, failure.getCause());
        assertEquals(List.of("inspect", "abort", "close"), fixture.connectionCalls);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void quarantinesWhenInspectionAndAbortFail() {
        SQLException inspection = new SQLException("inspection unavailable");
        SQLException abort = new SQLException("termination unconfirmed");
        Fixture fixture = new Fixture(true, inspection, abort);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readCanonicalReceipt);

        assertSame(inspection, failure.getCause());
        assertArrayEquals(new Throwable[] {abort}, inspection.getSuppressed());
        assertEquals(List.of("inspect", "abort"), fixture.connectionCalls);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void rejectedTransactionIsAbortedBeforeItCanBeClosed() {
        Fixture fixture = new Fixture(false, null, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readCanonicalReceipt);

        assertEquals("Business authority requires an unowned auto-commit connection", failure.getMessage());
        assertEquals(List.of("inspect", "abort", "close"), fixture.connectionCalls);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void rejectedTransactionStaysQuarantinedWhenAbortFails() {
        SQLException abort = new SQLException("termination unconfirmed");
        Fixture fixture = new Fixture(false, null, abort);

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::readCanonicalReceipt);

        assertEquals("Business authority requires an unowned auto-commit connection", failure.getMessage());
        assertArrayEquals(new Throwable[] {abort}, failure.getSuppressed());
        assertEquals(List.of("inspect", "abort"), fixture.connectionCalls);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void successfulCanonicalReadClosesOnlyOwnedJdbcResources() {
        Fixture fixture = new Fixture(true, null, null);

        assertEquals(Optional.empty(), fixture.readCanonicalReceipt());

        assertEquals(List.of("inspect", "close"), fixture.connectionCalls);
        assertEquals(1, fixture.prepares);
        assertEquals(1, fixture.resultCloses);
        assertEquals(1, fixture.statementCloses);
    }

    private static final class Fixture {
        private final boolean autoCommit;
        private final SQLException inspectionFailure;
        private final SQLException abortFailure;
        private final List<String> connectionCalls = new ArrayList<>();
        private int prepares;
        private int statementCloses;
        private int resultCloses;

        private Fixture(boolean autoCommit, SQLException inspectionFailure, SQLException abortFailure) {
            this.autoCommit = autoCommit;
            this.inspectionFailure = inspectionFailure;
            this.abortFailure = abortFailure;
        }

        private Optional<String> readCanonicalReceipt() {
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
                    connectionCalls.add("inspect");
                    if (inspectionFailure != null) throw inspectionFailure;
                    yield autoCommit;
                }
                case "prepareStatement" -> { prepares++; yield statement; }
                case "abort" -> {
                    connectionCalls.add("abort");
                    if (abortFailure != null) throw abortFailure;
                    yield null;
                }
                case "close" -> { connectionCalls.add("close"); yield null; }
                default -> throw new AssertionError("Unexpected connection call: " + method.getName());
            });
            DataSource source = proxy(DataSource.class, (instance, method, args) -> {
                if (method.getName().equals("getConnection")) return connection;
                throw new AssertionError("Unexpected DataSource call: " + method.getName());
            });
            return new PostgresBusinessReceipts(source, "scope", 10).canonicalReceipt(OPERATION);
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
        }
    }
}
