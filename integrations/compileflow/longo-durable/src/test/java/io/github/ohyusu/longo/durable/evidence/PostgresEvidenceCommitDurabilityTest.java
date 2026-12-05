package io.github.ohyusu.longo.durable.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Real PostgreSQL evidence commit boundaries. Each test uses a distinct namespace; the caller
 * supplies a disposable database. This class never cleans or drops a database or schema.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class PostgresEvidenceCommitDurabilityTest {
    private static DataSource database;

    @BeforeAll
    static void schema() {
        var pg = new PGSimpleDataSource();
        pg.setURL(System.getenv("LONGO_DURABLE_TEST_URL"));
        pg.setUser(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        pg.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        pg.setConnectTimeout(3);
        pg.setSocketTimeout(15);
        database = pg;
        Flyway.configure().dataSource(database).baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        Flyway.configure().dataSource(database).table("cfa_evidence_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo/durable").load().migrate();
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "remote_apply"})
    void originalEvidenceWritesRequireDurableCommitAndRestoreBorrowedSession(String inherited) throws Exception {
        CommitModes modes = new CommitModes(inherited);
        String tenant = namespace();
        var store = new PostgresDurableEvidenceStore(modes.wrap(database), tenant, 5);
        byte[] request = "original frozen request".getBytes(StandardCharsets.UTF_8);
        byte[] result = "original observed result".getBytes(StandardCharsets.UTF_8);
        String requestRef = digest(request), resultRef = digest(result);
        String run = UUID.randomUUID().toString(), effect = UUID.randomUUID().toString();

        store.put(requestRef, request);
        store.put(resultRef, result);
        store.confirm(run, effect, "tool:request", requestRef, resultRef);

        assertThat(store.get(requestRef)).containsExactly(request);
        assertThat(store.get(resultRef)).containsExactly(result);
        assertThat(store.receipt(run, effect, "tool:request", requestRef)).contains(resultRef);
        String required = "remote_apply".equals(inherited) ? "remote_apply" : "on";
        assertThat(modes.atMutation).isNotEmpty().allMatch(required::equals);
        assertThat(modes.mutationIsolation).isNotEmpty()
                .allMatch(value -> value == Connection.TRANSACTION_READ_COMMITTED);
        assertThat(modes.atCommit).containsExactly(required, required, required);
        assertThat(modes.atRelease).isNotEmpty().allMatch(inherited::equals);
        assertThat(modes.releaseIsolation).allMatch(value -> value == Connection.TRANSACTION_REPEATABLE_READ);
        assertThat(modes.releaseAutoCommit).allMatch(Boolean::booleanValue);
        assertThat(modes.borrowed).isFalse();
    }

    @Test
    void failedDurabilityConfigurationCannotPublishEvidence() throws Exception {
        CommitModes modes = new CommitModes("off");
        modes.failConfiguration = true;
        String tenant = namespace();
        byte[] bytes = "must not be acknowledged".getBytes(StandardCharsets.UTF_8);
        var store = new PostgresDurableEvidenceStore(modes.wrap(database), tenant, 5);

        assertThatThrownBy(() -> store.put(digest(bytes), bytes))
                .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(SQLException.class);

        assertThat(modes.atMutation).isEmpty();
        assertThat(modes.atCommit).isEmpty();
        assertThat(modes.atRelease).containsExactly("off");
        assertThat(modes.releaseIsolation).containsExactly(Connection.TRANSACTION_REPEATABLE_READ);
        try (var c = database.getConnection();
                var s = c.prepareStatement("SELECT count(*) FROM cfa_material_storage_namespace WHERE tenant=?")) {
            s.setString(1, tenant);
            try (var rows = s.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isZero();
            }
        }
    }

    @Test
    void lostReceiptCommitAcknowledgementKeepsTheOriginalWinnerRecoverable() throws Exception {
        String tenant = namespace();
        var plain = new PostgresDurableEvidenceStore(database, tenant, 5);
        byte[] request = "original request".getBytes(StandardCharsets.UTF_8);
        byte[] result = "accepted result".getBytes(StandardCharsets.UTF_8);
        byte[] different = "conflicting result".getBytes(StandardCharsets.UTF_8);
        String requestRef = digest(request), resultRef = digest(result), differentRef = digest(different);
        plain.put(requestRef, request);
        plain.put(resultRef, result);
        plain.put(differentRef, different);
        String run = UUID.randomUUID().toString(), effect = UUID.randomUUID().toString();
        CommitModes modes = new CommitModes("off");
        modes.loseCommitAck.set(true);
        var uncertain = new PostgresDurableEvidenceStore(modes.wrap(database), tenant, 5);

        assertThatThrownBy(() -> uncertain.confirm(run, effect, "tool", requestRef, resultRef))
                .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(SQLException.class);

        assertThat(modes.atCommit).containsExactly("on");
        assertThat(modes.aborts).hasValue(1);
        assertThat(modes.borrowed).isFalse();
        assertThat(plain.receipt(run, effect, "tool", requestRef)).contains(resultRef);
        plain.confirm(run, effect, "tool", requestRef, resultRef);
        assertThatThrownBy(() -> plain.confirm(run, effect, "tool", requestRef, differentRef))
                .isInstanceOf(IllegalStateException.class).hasMessage("Conflicting Effect observation receipts");
        assertThat(plain.receipt(run, effect, "tool", requestRef)).contains(resultRef);
    }

    private static String namespace() {
        return "commit-evidence-" + UUID.randomUUID();
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static final class CommitModes {
        final String inherited;
        final AtomicBoolean borrowed = new AtomicBoolean();
        final AtomicBoolean loseCommitAck = new AtomicBoolean();
        final AtomicInteger aborts = new AtomicInteger();
        final List<String> atMutation = new ArrayList<>(), atCommit = new ArrayList<>(), atRelease = new ArrayList<>();
        final List<Integer> mutationIsolation = new ArrayList<>(), releaseIsolation = new ArrayList<>();
        final List<Boolean> releaseAutoCommit = new ArrayList<>();
        boolean failConfiguration;

        CommitModes(String inherited) {
            if (!List.of("off", "remote_apply").contains(inherited)) throw new IllegalArgumentException();
            this.inherited = inherited;
        }

        DataSource wrap(DataSource original) {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                    (proxy, method, args) -> {
                if (!method.getName().equals("getConnection")) return invoke(original, method, args);
                if (!borrowed.compareAndSet(false, true)) {
                    throw new AssertionError("Evidence confirmation borrowed another connection before releasing its transaction");
                }
                Connection physical = null;
                try {
                    physical = (Connection) invoke(original, method, args);
                    try (var s = physical.createStatement()) {
                        s.execute("SET SESSION synchronous_commit = " + inherited);
                    }
                    physical.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                    return wrap(physical);
                } catch (Throwable failure) {
                    if (physical != null) {
                        try { physical.close(); } catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
                    }
                    borrowed.set(false);
                    throw failure;
                }
            });
        }

        private Connection wrap(Connection physical) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                    (proxy, method, args) -> {
                String name = method.getName();
                if (name.equals("close")) {
                    try {
                        if (!physical.isClosed()) {
                            atRelease.add(setting(physical));
                            releaseIsolation.add(physical.getTransactionIsolation());
                            releaseAutoCommit.add(physical.getAutoCommit());
                        }
                        return invoke(physical, method, args);
                    } finally { borrowed.set(false); }
                }
                String sql = name.equals("prepareStatement") ? (String) args[0] : "";
                if (failConfiguration && sql.contains("synchronous_commit")) {
                    throw new SQLException("injected durability configuration failure");
                }
                if (name.equals("commit")) atCommit.add(setting(physical));
                if (name.equals("abort")) aborts.incrementAndGet();
                Object value = invoke(physical, method, args);
                if (name.equals("commit") && loseCommitAck.compareAndSet(true, false)) {
                    throw new SQLException("injected acknowledgement loss after real COMMIT");
                }
                if (sql.startsWith("INSERT INTO cfa_")) {
                    PreparedStatement statement = (PreparedStatement) value;
                    return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class},
                            (p, action, arguments) -> {
                        if (action.getName().equals("executeUpdate")) {
                            atMutation.add(setting(physical));
                            mutationIsolation.add(physical.getTransactionIsolation());
                        }
                        return invoke(statement, action, arguments);
                    });
                }
                return value;
            });
        }

        private static String setting(Connection c) throws SQLException {
            try (var s = c.createStatement(); var rows = s.executeQuery("SHOW synchronous_commit")) {
                if (!rows.next()) throw new SQLException("Missing synchronous_commit");
                return rows.getString(1);
            }
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
