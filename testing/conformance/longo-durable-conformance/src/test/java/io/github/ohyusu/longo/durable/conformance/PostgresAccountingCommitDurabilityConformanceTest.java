package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Real PostgreSQL owned-transaction boundaries for model accounting and target business receipts.
 * Observes actual server settings immediately before JDBC commit, then verifies pool-return state.
 * This is not a power-loss, replica failover or remote-provider exactly-once test.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class PostgresAccountingCommitDurabilityConformanceTest {
    private static DataSource database;

    @BeforeAll
    static void schema() throws SQLException {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
        Flyway.configure().dataSource(database).table("cfa_business_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo-business/postgres").load().migrate();
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS cfa_commit_boundary_probe "
                    + "(id text PRIMARY KEY, result text NOT NULL)");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "local", "remote_write", "on", "remote_apply"})
    void accountingSetsIsolationBeforeItsFirstQueryAndDurablyCommitsTheOriginalAttempt(String originalMode)
            throws SQLException {
        ObservedConnections observed = new ObservedConnections(originalMode);
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(observed.source(), tenant, 5);
        var policy = new ModelAttemptPolicy("commit-boundary-test", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofSeconds(5), 2, Set.of());
        var reservation = new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity(run, "call", 1),
                "a".repeat(64), policy, new ModelAttemptCost(new BigDecimal("0.4"), true),
                BigDecimal.ONE, Instant.now().plusSeconds(30));

        assertThat(store.reserve(reservation)).isTrue();
        assertThat(store.reserve(reservation)).isFalse();
        var response = new ModelResponse(AgentMessage.assistant(MessageId.of("response"), "original", List.of()),
                Optional.of("provider-response"), ModelResponseStatus.COMPLETE, "stop",
                new ModelUsage(1, 1, new BigDecimal("0.2")), Map.of());
        var committed = store.respond(reservation.identity(), response);

        var reopened = new PostgresModelAttemptStore(observed.source(), tenant, 5);
        assertThat(reopened.find(reservation.identity())).contains(committed);
        assertThat(reopened.usage(run).decisionCost()).isEqualByComparingTo("0.2");
        assertThat(observed.commits).hasSizeGreaterThanOrEqualTo(3);
        observed.assertBoundaries();
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "local", "remote_write", "on", "remote_apply"})
    void externalIntentAndAtomicBusinessReceiptUseTheSameDurableCommitFloor(String originalMode)
            throws SQLException {
        ObservedConnections observed = new ObservedConnections(originalMode);
        String scope = UUID.randomUUID().toString();
        var receipts = new PostgresBusinessReceipts(observed.source(), scope, 5);
        var external = operation(scope, "external");
        assertThat(receipts.registerExternal(external)).isTrue();
        assertThat(receipts.registerExternal(external)).isFalse();
        assertThat(receipts.query(external).kind()).isEqualTo(BusinessProof.Kind.UNKNOWN);
        receipts.confirm(external, "original remote receipt");
        assertThat(new PostgresBusinessReceipts(observed.source(), scope, 5).canonicalReceipt(external))
                .contains("original remote receipt");

        var atomic = operation(scope, "atomic");
        var executions = new AtomicInteger();
        String expected = "原始业务回执";
        assertThat(receipts.execute(atomic, connection -> {
            executions.incrementAndGet();
            insert(connection, atomic.businessKey(), expected);
            return expected;
        })).isEqualTo(expected);
        assertThat(receipts.execute(atomic, connection -> {
            executions.incrementAndGet();
            throw new AssertionError("An original receipt must prevent a second business mutation");
        })).isEqualTo(expected);
        assertThat(executions).hasValue(1);
        assertThat(rows(atomic.businessKey())).isEqualTo(1);
        assertThat(receipts.query(atomic).kind()).isEqualTo(BusinessProof.Kind.OPERATION_RESULT);
        assertThat(observed.commits).hasSize(5);
        observed.assertBoundaries();
    }

    @Test
    void failedBusinessSqlRollsBackMutationAndReceiptAndRestoresTheBorrowedConnection() throws SQLException {
        ObservedConnections observed = new ObservedConnections("off");
        String scope = UUID.randomUUID().toString();
        var operation = operation(scope, "rollback");
        var receipts = new PostgresBusinessReceipts(observed.source(), scope, 5);
        assertThatThrownBy(() -> receipts.execute(operation, connection -> {
            insert(connection, operation.businessKey(), "must roll back");
            throw new SQLException("Injected SQL work failure");
        })).isInstanceOf(IllegalStateException.class).hasRootCauseMessage("Injected SQL work failure");
        assertThat(rows(operation.businessKey())).isZero();
        assertThat(receipts.canonicalReceipt(operation)).isEmpty();
        assertThat(observed.commits).isEmpty();
        observed.assertBoundaries();
    }

    private static BusinessOperation operation(String scope, String label) {
        String key = label + "-" + UUID.randomUUID();
        return new BusinessOperation(scope, key, key, "a".repeat(64));
    }

    private static void insert(Connection connection, String key, String result) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO cfa_commit_boundary_probe VALUES (?,?)")) {
            statement.setString(1, key);
            statement.setString(2, result);
            statement.executeUpdate();
        }
    }

    private static int rows(String key) throws SQLException {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement("SELECT count(*) FROM cfa_commit_boundary_probe WHERE id=?")) {
            statement.setString(1, key);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private record Settings(boolean autoCommit, String synchronousCommit, String isolation) {}

    private static Settings settings(Connection connection) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        try (var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT current_setting('synchronous_commit'),"
                        + "current_setting('transaction_isolation')")) {
            rows.next();
            return new Settings(autoCommit, rows.getString(1), rows.getString(2));
        }
    }

    private static final class ObservedConnections {
        private final String originalMode;
        private final List<Settings> commits = new ArrayList<>();
        private final List<Settings> returned = new ArrayList<>();

        private ObservedConnections(String originalMode) {
            this.originalMode = originalMode;
        }

        private DataSource source() {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                    new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        if (!method.getName().equals("getConnection")) return invoke(database, method, args);
                        Connection connection = (Connection) invoke(database, method, args);
                        try {
                            try (var statement = connection.prepareStatement(
                                    "SELECT set_config('synchronous_commit', ?, false)")) {
                                statement.setString(1, originalMode);
                                statement.execute();
                            }
                            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                        } catch (Throwable failure) {
                            connection.close();
                            throw failure;
                        }
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class}, (handle, operation, values) -> {
                                    if (operation.getName().equals("commit")) commits.add(settings(connection));
                                    if (operation.getName().equals("close")) {
                                        try {
                                            returned.add(settings(connection));
                                        } finally {
                                            connection.close();
                                        }
                                        return null;
                                    }
                                    return invoke(connection, operation, values);
                                });
                    });
        }

        private void assertBoundaries() {
            String required = originalMode.equals("off") ? "on" : originalMode;
            assertThat(commits).allSatisfy(settings ->
                    assertThat(settings).isEqualTo(new Settings(false, required, "read committed")));
            assertThat(returned).isNotEmpty().allSatisfy(settings ->
                    assertThat(settings).isEqualTo(new Settings(true, originalMode, "repeatable read")));
        }
    }

    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }
}
