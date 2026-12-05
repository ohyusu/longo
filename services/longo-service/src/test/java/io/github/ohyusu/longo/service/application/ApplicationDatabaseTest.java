package io.github.ohyusu.longo.service.application;

import com.zaxxer.hikari.HikariDataSource;
import java.io.PrintWriter;
import java.lang.reflect.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ApplicationDatabaseTest {
    @Test void reusesPhysicalConnectionAndResetsBorrowedStateWithoutChangingIdentity() throws Exception {
        PhysicalSource physical = new PhysicalSource();
        try (var source = new ApplicationConfiguration.Database(physical)) {
            assertEquals(0, physical.opened.get(), "Configuration must not connect before launch owns the source");
            PhysicalConnection original;
            try (Connection first = source.getConnection()) {
                original = first.unwrap(PhysicalConnection.class);
                first.setAutoCommit(false);
                first.setReadOnly(true);
            }
            try (Connection second = source.getConnection()) {
                assertSame(original, second.unwrap(PhysicalConnection.class));
                assertTrue(second.getAutoCommit());
                assertFalse(second.isReadOnly());
            }
            for (int count = 0; count < 20; count++) {
                try (Connection ignored = source.getConnection()) { assertFalse(ignored.isClosed()); }
            }
            assertTrue(physical.opened.get() <= 2, "Sequential reads reuse the bounded idle set");
            assertThrows(SQLFeatureNotSupportedException.class, () -> source.getConnection("other", "identity"));
            assertThrows(SQLException.class, () -> source.unwrap(HikariDataSource.class));
            assertEquals("Database[redacted]", source.toString());
        }
        assertEquals(physical.opened.get(), physical.closed.get());
    }

    @Test void exhaustedPoolTimesOutAndCloseReleasesBorrowedConnections() throws Exception {
        PhysicalSource physical = new PhysicalSource();
        var source = new ApplicationConfiguration.Database(physical);
        List<Connection> held = new ArrayList<>();
        try {
            for (int count = 0; count < 16; count++) held.add(source.getConnection());
            long started = System.nanoTime();
            assertTimeoutPreemptively(Duration.ofSeconds(6),
                    () -> assertThrows(SQLTransientConnectionException.class, source::getConnection));
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
            assertTrue(elapsedMillis >= 2_500 && elapsedMillis < 6_000, "Borrow must expire at the bounded pool wait");
            assertEquals(16, physical.opened.get());
            source.close();
            assertEquals(16, physical.closed.get());
            assertThrows(SQLException.class, source::getConnection);
        } finally {
            for (Connection connection : held) connection.close();
            source.close();
        }
        assertEquals(16, physical.closed.get(), "Repeated close must not re-close physical connections");
    }

    @Test void failedLaunchCleanupReleasesSourceEvenWhenApplicationCleanupFails() throws Exception {
        Method cleanup = ManagedApplications.class.getDeclaredMethod("close", List.class);
        cleanup.setAccessible(true);
        for (Throwable failure : List.of(new Exception("application close failed"), new AssertionError("application close failed"))) {
            PhysicalSource physical = new PhysicalSource();
            var source = new ApplicationConfiguration.Database(physical);
            try (Connection ignored = source.getConnection()) { assertFalse(ignored.isClosed()); }
            List<String> order = new ArrayList<>();
            AutoCloseable application = () -> {
                order.add("application");
                // Host source is still available while the application resource is being released.
                try (Connection ignored = source.getConnection()) { assertFalse(ignored.isClosed()); }
                if (failure instanceof Exception checked) throw checked;
                throw (Error) failure;
            };
            AutoCloseable database = () -> { order.add("source"); source.close(); };
            try {
                InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                        () -> cleanup.invoke(null, List.of(database, application)));
                Throwable actual = thrown.getCause();
                assertSame(failure, actual instanceof IllegalStateException ? actual.getCause() : actual);
                assertEquals(List.of("application", "source"), order);
                assertEquals(physical.opened.get(), physical.closed.get());
                assertThrows(SQLException.class, source::getConnection);
            } finally {
                source.close();
            }
        }
    }

    @Test void cleanupContinuesWhenResourcesThrowTheSameFailureInstance() throws Exception {
        Method cleanup = ManagedApplications.class.getDeclaredMethod("close", List.class);
        cleanup.setAccessible(true);
        Exception shared = new Exception("shared application close failure");
        List<String> order = new ArrayList<>();
        AutoCloseable source = () -> order.add("source");
        AutoCloseable first = () -> { order.add("first"); throw shared; };
        AutoCloseable second = () -> { order.add("second"); throw shared; };
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> cleanup.invoke(null, List.of(source, first, second)));
        assertEquals(List.of("second", "first", "source"), order,
                "Self-suppression must not prevent the host source from closing");
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        assertSame(shared, thrown.getCause().getCause());
        assertEquals(0, shared.getSuppressed().length);
    }

    private interface PhysicalConnection extends Connection {}

    /** JDBC boundary double only; the pool, proxy lifecycle, reset and timed wait are real Hikari code. */
    private static final class PhysicalSource implements DataSource {
        final AtomicInteger opened = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        @Override public Connection getConnection() {
            opened.incrementAndGet();
            AtomicBoolean ended = new AtomicBoolean();
            AtomicBoolean autoCommit = new AtomicBoolean(true);
            AtomicBoolean readOnly = new AtomicBoolean();
            AtomicInteger networkTimeout = new AtomicInteger();
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PhysicalConnection.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "close", "abort" -> { if (ended.compareAndSet(false, true)) closed.incrementAndGet(); yield null; }
                        case "isClosed" -> ended.get();
                        case "isValid" -> !ended.get();
                        case "getAutoCommit" -> autoCommit.get();
                        case "setAutoCommit" -> { autoCommit.set((Boolean) args[0]); yield null; }
                        case "isReadOnly" -> readOnly.get();
                        case "setReadOnly" -> { readOnly.set((Boolean) args[0]); yield null; }
                        case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                        case "getNetworkTimeout" -> networkTimeout.get();
                        case "setNetworkTimeout" -> { networkTimeout.set((Integer) args[1]); yield null; }
                        case "unwrap" -> ((Class<?>) args[0]).cast(proxy);
                        case "isWrapperFor" -> ((Class<?>) args[0]).isInstance(proxy);
                        case "toString" -> "PhysicalConnection[redacted]";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> {
                            if (method.getReturnType() == boolean.class) yield false;
                            if (method.getReturnType() == int.class) yield 0;
                            if (method.getReturnType() == long.class) yield 0L;
                            yield null;
                        }
                    });
        }
        @Override public Connection getConnection(String user, String password) { throw new AssertionError("Changed identity"); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter writer) {}
        @Override public void setLoginTimeout(int seconds) {}
        @Override public int getLoginTimeout() { return 3; }
        @Override public Logger getParentLogger() { return Logger.getGlobal(); }
        @Override public <T> T unwrap(Class<T> type) throws SQLException { throw new SQLException(); }
        @Override public boolean isWrapperFor(Class<?> type) { return false; }
        @Override public String toString() { return "PhysicalSource[redacted]"; }
    }
}
