package io.github.ohyusu.longo.durable.evidence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class PostgresModelAttemptStoreConnectionTest {
    @Test
    void inspectionFailureIsAbortedBeforePoolReturn() {
        Fixture fixture = new Fixture();
        fixture.inspectionFailure = new SQLException("connection state unavailable");

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::observe);

        assertSame(fixture.inspectionFailure, failure.getCause());
        assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void suppliedActiveTransactionIsRejectedAndAbortedBeforePoolReturn() {
        Fixture fixture = new Fixture();
        fixture.autoCommit = false;

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::observe);

        assertEquals("Accounting requires an owned transaction", failure.getMessage());
        assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void inspectionAndAbortFailureQuarantineTheConnection() {
        Fixture fixture = new Fixture();
        fixture.inspectionFailure = new SQLException("connection state unavailable");
        fixture.abortFailure = new SQLException("termination unconfirmed");

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::observe);

        assertSame(fixture.inspectionFailure, failure.getCause());
        assertArrayEquals(new Throwable[] {fixture.abortFailure}, fixture.inspectionFailure.getSuppressed());
        assertEquals(List.of("inspect", "abort"), fixture.events);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void rejectedActiveTransactionStaysQuarantinedWhenAbortFails() {
        Fixture fixture = new Fixture();
        fixture.autoCommit = false;
        fixture.abortFailure = new SQLException("termination unconfirmed");

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::observe);

        assertEquals("Accounting requires an owned transaction", failure.getMessage());
        assertArrayEquals(new Throwable[] {fixture.abortFailure}, failure.getSuppressed());
        assertEquals(List.of("inspect", "abort"), fixture.events);
        assertEquals(0, fixture.prepares);
    }

    @Test
    void closeFailureAfterConfirmedAbortDoesNotReplaceInspectionFailure() {
        Fixture fixture = new Fixture();
        fixture.inspectionFailure = new SQLException("connection state unavailable");
        fixture.closeFailure = new SQLException("pool handle close failed");

        IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::observe);

        assertSame(fixture.inspectionFailure, failure.getCause());
        assertArrayEquals(new Throwable[] {fixture.closeFailure}, fixture.inspectionFailure.getSuppressed());
        assertEquals(List.of("inspect", "abort", "close"), fixture.events);
        assertEquals(0, fixture.prepares);
    }

    private static final class Fixture {
        private final List<String> events = new ArrayList<>();
        private boolean autoCommit = true;
        private SQLException inspectionFailure;
        private SQLException abortFailure;
        private SQLException closeFailure;
        private int prepares;

        private void observe() {
            Connection connection = proxy(Connection.class, (instance, method, args) -> switch (method.getName()) {
                case "getAutoCommit" -> {
                    events.add("inspect");
                    if (inspectionFailure != null) throw inspectionFailure;
                    yield autoCommit;
                }
                case "abort" -> {
                    events.add("abort");
                    if (abortFailure != null) throw abortFailure;
                    yield null;
                }
                case "close" -> {
                    events.add("close");
                    if (closeFailure != null) throw closeFailure;
                    yield null;
                }
                case "prepareStatement" -> {
                    prepares++;
                    throw new AssertionError("SQL must not execute on an unowned or unverified connection");
                }
                default -> throw new AssertionError("Unexpected Connection call: " + method.getName());
            });
            DataSource source = proxy(DataSource.class, (instance, method, args) -> {
                if (method.getName().equals("getConnection")) return connection;
                throw new AssertionError("Unexpected DataSource call: " + method.getName());
            });
            new PostgresModelAttemptStore(source, "tenant", 10).observeCall("run", "call");
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
