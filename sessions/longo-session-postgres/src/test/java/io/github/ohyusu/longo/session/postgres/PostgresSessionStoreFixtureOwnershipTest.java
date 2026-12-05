package io.github.ohyusu.longo.session.postgres;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PostgresSessionStoreFixtureOwnershipTest {
    @Test
    void failedWrapperSetupClosesTheConnectionBeforeRethrowing() throws Exception {
        SQLException primary = new SQLException("fixture setup failed");
        JdbcFixture fixture = new JdbcFixture(primary, null);
        assertSame(primary, assertThrows(SQLException.class, () -> wrapped(fixture).getConnection()));
        assertEquals(1, fixture.connectionRequests);
        assertEquals(1, fixture.connectionCloses);
    }

    @Test
    void failedCloseIsSuppressedWithoutReplacingTheSetupFailure() throws Exception {
        SQLException primary = new SQLException("fixture setup failed");
        SQLException cleanup = new SQLException("fixture close failed");
        JdbcFixture fixture = new JdbcFixture(primary, cleanup);
        assertSame(primary, assertThrows(SQLException.class, () -> wrapped(fixture).getConnection()));
        assertEquals(1, fixture.connectionCloses);
        assertArrayEquals(new Throwable[] {cleanup}, primary.getSuppressed());
    }

    @Test
    void identicalSetupAndCleanupFailureDoesNotCauseSelfSuppression() throws Exception {
        SQLException primary = new SQLException("same setup and close failure");
        JdbcFixture fixture = new JdbcFixture(primary, primary);
        assertSame(primary, assertThrows(SQLException.class, () -> wrapped(fixture).getConnection()));
        assertEquals(1, fixture.connectionCloses);
        assertEquals(0, primary.getSuppressed().length);
    }

    @Test
    void successfulWrapperTransfersTheConnectionAndCredentialOverloadStillRejects() throws Exception {
        JdbcFixture fixture = new JdbcFixture(null, null);
        DataSource source = wrapped(fixture);
        assertThrows(SQLFeatureNotSupportedException.class, () -> source.getConnection("unused", "unused"));
        assertEquals(0, fixture.connectionRequests);
        try (Connection connection = source.getConnection()) {
            assertEquals(1, fixture.connectionRequests);
            assertEquals(1, fixture.statementCloses);
            assertEquals(1, fixture.resultCloses);
            assertEquals(0, fixture.connectionCloses);
        }
        assertEquals(1, fixture.connectionCloses);
    }

    private static DataSource wrapped(JdbcFixture fixture) throws Exception {
        // Construct the existing private JDBC test wrapper; no @BeforeEach or real database is invoked.
        Class<?> type = Class.forName(PostgresSessionStoreIT.class.getName() + "$TerminateBeforeCommitDataSource");
        var constructor = type.getDeclaredConstructor(DataSource.class);
        constructor.setAccessible(true);
        return (DataSource) constructor.newInstance(fixture.source());
    }

    private static final class JdbcFixture {
        private final SQLException setupFailure;
        private final SQLException closeFailure;
        private int connectionRequests;
        private int connectionCloses;
        private int statementCloses;
        private int resultCloses;
        private int row;

        private JdbcFixture(SQLException setupFailure, SQLException closeFailure) {
            this.setupFailure = setupFailure;
            this.closeFailure = closeFailure;
        }

        private DataSource source() {
            return proxy(DataSource.class, (object, method, arguments) -> {
                if (method.getName().equals("getConnection") && method.getParameterCount() == 0) {
                    connectionRequests++;
                    return connection();
                }
                throw new AssertionError("Unexpected DataSource call: " + method.getName());
            });
        }

        private Connection connection() {
            return proxy(Connection.class, (object, method, arguments) -> {
                if (method.getName().equals("prepareStatement")) {
                    assertEquals("SELECT pg_backend_pid()", arguments[0]);
                    if (setupFailure != null) {
                        throw setupFailure;
                    }
                    return statement();
                }
                if (method.getName().equals("close")) {
                    connectionCloses++;
                    if (closeFailure != null) {
                        throw closeFailure;
                    }
                    return null;
                }
                throw new AssertionError("Unexpected Connection call: " + method.getName());
            });
        }

        private PreparedStatement statement() {
            return proxy(PreparedStatement.class, (object, method, arguments) -> {
                if (method.getName().equals("executeQuery")) {
                    return proxy(ResultSet.class, (result, operation, values) -> switch (operation.getName()) {
                        case "next" -> row++ == 0;
                        case "getInt" -> 7;
                        case "close" -> {
                            resultCloses++;
                            yield null;
                        }
                        default -> throw new AssertionError("Unexpected ResultSet call: " + operation.getName());
                    });
                }
                if (method.getName().equals("close")) {
                    statementCloses++;
                    return null;
                }
                throw new AssertionError("Unexpected PreparedStatement call: " + method.getName());
            });
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
