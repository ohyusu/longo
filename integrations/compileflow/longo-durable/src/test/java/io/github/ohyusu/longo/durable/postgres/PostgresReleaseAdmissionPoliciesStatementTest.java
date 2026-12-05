package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostgresReleaseAdmissionPoliciesStatementTest {
    private static final String NAMESPACE = "statement-test";

    @Test
    void closesTheUnreturnedStatementWhenTimeoutSetupFails() throws Exception {
        SQLException setup = new SQLException("timeout setup unavailable");
        Fixture fixture = new Fixture(setup, null);
        assertSame(setup, assertThrows(SQLException.class, fixture::initialized));
        assertEquals(List.of("timeout", "statement.close"), fixture.calls);
        assertEquals(0, fixture.executions);
    }

    @Test
    void preservesSetupFailureAndSuppressesCloseFailure() throws Exception {
        SQLException setup = new SQLException("timeout setup unavailable");
        SQLException close = new SQLException("statement close unavailable");
        Fixture fixture = new Fixture(setup, close);
        assertSame(setup, assertThrows(SQLException.class, fixture::initialized));
        assertArrayEquals(new Throwable[] {close}, setup.getSuppressed());
        assertEquals(List.of("timeout", "statement.close"), fixture.calls);
        assertEquals(0, fixture.executions);
    }

    @Test
    void aRepeatedFailureInstanceDoesNotReplaceTheSetupFailure() throws Exception {
        SQLException setup = new SQLException("timeout setup unavailable");
        Fixture fixture = new Fixture(setup, setup);
        assertSame(setup, assertThrows(SQLException.class, fixture::initialized));
        assertEquals(0, setup.getSuppressed().length);
        assertEquals(List.of("timeout", "statement.close"), fixture.calls);
        assertEquals(0, fixture.executions);
    }

    @Test
    void normalReadClosesOwnedResultsAndStatementsWhileBorrowingTheConnection() throws Exception {
        Fixture fixture = new Fixture(null, null);
        assertFalse(fixture.initialized());
        assertEquals(2, fixture.executions);
        assertEquals(List.of("timeout", "execute", "result.close", "statement.close",
                "timeout", "execute", "result.close", "statement.close"), fixture.calls);
    }

    private static final class Fixture {
        private final SQLException setupFailure;
        private final SQLException closeFailure;
        private final List<String> calls = new ArrayList<>();
        private int executions;

        private Fixture(SQLException setupFailure, SQLException closeFailure) {
            this.setupFailure = setupFailure;
            this.closeFailure = closeFailure;
        }

        private boolean initialized() throws Exception {
            try (var source = getClass().getResourceAsStream("/material-v2/readonly-profile.json")) {
                var profile = ProfileReaderV1.readEffective(Objects.requireNonNull(source).readAllBytes(), 1_048_576);
                var settings = new SessionContractSettings(profile, "sha256:" + "a".repeat(64),
                        NAMESPACE, 1, 1, 1, release -> Optional.empty(), (actor, owner, action) -> false);
                return new PostgresReleaseAdmissionPolicies("scope", settings).initialized(connection());
            }
        }

        private Connection connection() {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getAutoCommit" -> false;
                        case "prepareStatement" -> statement((String) args[0]);
                        default -> throw new AssertionError("Unexpected borrowed Connection operation: " + method.getName());
                    });
        }

        private PreparedStatement statement(String sql) {
            boolean domain = sql.startsWith("SELECT content_tenant FROM cfa_durable_application_domain");
            assertTrue(domain || sql.startsWith("SELECT EXISTS(SELECT 1 FROM cfa_release_admission_policy_head"));
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "setQueryTimeout" -> {
                            assertEquals(10, args[0]); calls.add("timeout");
                            if (setupFailure != null) throw setupFailure;
                            yield null;
                        }
                        case "setString" -> null;
                        case "executeQuery" -> {
                            executions++; calls.add("execute"); yield rows(domain);
                        }
                        case "close" -> {
                            calls.add("statement.close");
                            if (closeFailure != null) throw closeFailure;
                            yield null;
                        }
                        default -> throw new AssertionError("Unexpected Statement operation: " + method.getName());
                    });
        }

        private ResultSet rows(boolean domain) {
            boolean[] first = {true};
            return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ResultSet.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "next" -> { boolean value = first[0]; first[0] = false; yield value; }
                        case "getString" -> { assertTrue(domain); yield NAMESPACE; }
                        case "getBoolean" -> { assertFalse(domain); yield false; }
                        case "close" -> { calls.add("result.close"); yield null; }
                        default -> throw new AssertionError("Unexpected ResultSet operation: " + method.getName());
                    });
        }
    }
}
