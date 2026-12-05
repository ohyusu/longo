package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.spi.store.DurableDigests;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;

/** Real protocol transactions and history reconstruction over a capacity-one JDBC boundary. */
class PostgresHistoryReadConnectionTest {
    private static final String SESSION = "history-connection";
    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final AgentMessage INPUT = AgentMessage.user(MessageId.of("input"), "Read");
    private static final AgentMessage ANSWER = AgentMessage.assistant(MessageId.of("answer"), "Done", List.of());

    @Test void captureKeepsHeadFactsAndOriginalRunProofInOneTransaction() {
        try (Fixture f = new Fixture()) {
            var history = new PostgresDurableAgentHistory(f.protocol).capture(SESSION, 16);
            assertAll(
                    () -> assertThat(history.messages()).containsExactly(INPUT, ANSWER),
                    () -> assertThat(history.snapshotHead()).isEqualTo(2),
                    () -> assertThat(f.borrows).isEqualTo(1),
                    () -> assertThat(f.queryConnections).hasSize(1),
                    () -> assertThat(f.commits).isEqualTo(1),
                    () -> assertThat(f.rollbacks).isZero(),
                    () -> assertThat(f.outstanding).isZero());
            assertThat(f.queryKinds).containsExactlyInAnyOrder("head", "facts", "admission");
        }
    }

    @Test void exactSnapshotUsesOneConnectionForEveryRead() {
        try (Fixture f = new Fixture()) {
            var history = new PostgresDurableAgentHistory(f.protocol).atSnapshot(SESSION, 2, 16);
            assertAll(
                    () -> assertThat(history.messages()).containsExactly(INPUT, ANSWER),
                    () -> assertThat(f.borrows).isEqualTo(1),
                    () -> assertThat(f.queryConnections).hasSize(1),
                    () -> assertThat(f.commits).isEqualTo(1),
                    () -> assertThat(f.outstanding).isZero());
        }
    }

    @Test void corruptFactStillRejectsAndRollsBackTheOriginalReadOwner() {
        try (Fixture f = new Fixture()) {
            f.corruptDigest = true;
            assertThatThrownBy(() -> new PostgresDurableAgentHistory(f.protocol).atSnapshot(SESSION, 2, 16))
                    .isInstanceOfSatisfying(DurableAgentProtocolException.class,
                            failure -> assertThat(failure.failure()).isEqualTo(Failure.PROTOCOL_CONFLICT));
            assertAll(
                    () -> assertThat(f.borrows).isEqualTo(1),
                    () -> assertThat(f.commits).isZero(),
                    () -> assertThat(f.rollbacks).isEqualTo(1),
                    () -> assertThat(f.outstanding).isZero());
        }
    }

    @Test void borrowedConnectionKeepsCommitAndCloseWithItsOriginalCaller() {
        try (Fixture f = new Fixture()) {
            var reader = new PostgresDurableAgentHistory(f.protocol);
            var history = f.protocol.transaction(connection -> {
                var snapshot = reader.atSnapshot(connection, SESSION, 2, 16);
                assertAll(
                        () -> assertThat(f.borrows).isEqualTo(1),
                        () -> assertThat(f.commits).isZero(),
                        () -> assertThat(f.rollbacks).isZero(),
                        () -> assertThat(f.outstanding).isEqualTo(1),
                        () -> assertThat(connection.isClosed()).isFalse(),
                        () -> assertThat(connection.getAutoCommit()).isFalse());
                return snapshot;
            });
            assertThat(history.messages()).containsExactly(INPUT, ANSWER);
            assertThat(f.commits).isEqualTo(1);
            assertThat(f.outstanding).isZero();
        }
    }

    private static final class Fixture implements AutoCloseable {
        int borrows, outstanding, commits, rollbacks;
        boolean corruptDigest;
        final Set<Integer> queryConnections = new HashSet<>();
        final Set<String> queryKinds = new HashSet<>();
        final DurableStore.Emission input = PostgresDurableAgentHistory.inputFact(List.of(INPUT), 0);
        final DurableStore.Emission answer = new DurableStore.Emission(DurableAgentEmissionSource.SCHEMA,
                new DurableStore.Envelope(JsonMapper.builder().build().writeValueAsBytes(Map.of(
                        "schemaVersion", 1, "runId", RUN.toString(), "sourceFrame", "frame",
                        "fromMessage", 2, "toMessage", 3, "messages", AgentObservationCodec.encodeMessages(List.of(ANSWER)),
                        "usage", Map.of(), "phase", "MODEL", "outcome", Map.of()))));
        final DataSource source = proxy(DataSource.class, (ignored, method, args) -> {
            if (method.getName().equals("getConnection")) return borrow();
            throw new AssertionError("Unexpected DataSource call: " + method.getName());
        });
        final DurableProcessEngine engine = DurableProcessEngineFactory.create(
                DurableProcessEngineConfig.builder(new PostgresDurableStore(source))
                        .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                        .extensionResources(com.alibaba.compileflow.common.extension.ExtensionResources.builder()
                                .bind(io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore.class,
                                        new io.github.ohyusu.longo.durable.evidence.TestEvidenceStore())
                                .bind(io.github.ohyusu.longo.durable.DurableAgentEventDestination.class,
                                        event -> { throw new AssertionError("History read cannot deliver events"); })
                                .bind(io.github.ohyusu.longo.durable.DurableAgentPublication.class,
                                        io.github.ohyusu.longo.durable.DurableAgentPublication.NONE).build()).build());
        final PostgresDurableAgentProtocol protocol = new PostgresDurableAgentProtocol("scope",
                PostgresDurableAdmission.bind(engine));

        private Connection borrow() throws SQLException {
            if (outstanding != 0) throw new SQLException("Capacity-one source cannot lend a second connection");
            int id = ++borrows;
            outstanding++;
            boolean[] autoCommit = {true}, closed = {false}, readOnly = {false};
            int[] isolation = {Connection.TRANSACTION_READ_COMMITTED};
            return proxy(Connection.class, (self, method, args) -> switch (method.getName()) {
                case "getAutoCommit" -> autoCommit[0];
                case "setAutoCommit" -> { autoCommit[0] = (boolean) args[0]; yield null; }
                case "isReadOnly" -> readOnly[0];
                case "setReadOnly" -> { readOnly[0] = (boolean) args[0]; yield null; }
                case "getTransactionIsolation" -> isolation[0];
                case "setTransactionIsolation" -> { isolation[0] = (int) args[0]; yield null; }
                case "createStatement" -> statement();
                case "prepareStatement" -> prepared(id, (String) args[0]);
                case "commit" -> { commits++; yield null; }
                case "rollback" -> { rollbacks++; yield null; }
                case "close", "abort" -> { if (!closed[0]) { closed[0] = true; outstanding--; } yield null; }
                case "isClosed" -> closed[0];
                case "isValid" -> !closed[0];
                case "toString" -> "history-jdbc-" + id;
                case "hashCode" -> System.identityHashCode(self);
                case "equals" -> self == args[0];
                default -> throw new AssertionError("Unexpected Connection call: " + method.getName());
            });
        }

        private Statement statement() {
            return proxy(Statement.class, (ignored, method, args) -> switch (method.getName()) {
                case "execute" -> {
                    String sql = (String) args[0];
                    if (!sql.startsWith("SET LOCAL ") && !sql.startsWith("SELECT pg_catalog.set_config("))
                        throw new AssertionError("Unexpected transaction SQL: " + sql);
                    yield true;
                }
                case "close" -> null;
                default -> throw new AssertionError("Unexpected Statement call: " + method.getName());
            });
        }

        private PreparedStatement prepared(int connection, String sql) {
            Map<Integer, Object> parameters = new HashMap<>();
            return proxy(PreparedStatement.class, (ignored, method, args) -> {
                String name = method.getName();
                if (name.equals("close") || name.equals("setFetchSize")) return null;
                if (name.startsWith("set")) { parameters.put((Integer) args[0], args[1]); return null; }
                if (name.equals("execute") && sql.startsWith("SELECT set_config(")) return true;
                if (name.equals("executeQuery")) {
                    queryConnections.add(connection);
                    return rows(query(sql, parameters));
                }
                throw new AssertionError("Unexpected prepared call: " + name + " / " + sql);
            });
        }

        private List<Map<Object, Object>> query(String sql, Map<Integer, Object> parameters) {
            assertThat(parameters.get(1)).isEqualTo("scope");
            if (sql.startsWith("SELECT head_position FROM cfa_durable_session_head")) {
                queryKinds.add("head");
                assertThat(parameters.get(2)).isEqualTo(SESSION);
                return List.of(Map.of(1, 2L));
            }
            if (sql.startsWith("SELECT position,origin_kind,run_id,emission_seq,request_id,schema_id,payload,digest")) {
                queryKinds.add("facts");
                assertThat(parameters.get(2)).isEqualTo(SESSION);
                long lower = (Long) parameters.get(3), upper = (Long) parameters.get(4);
                int limit = (Integer) parameters.get(5);
                return List.of(fact(2, answer), fact(1, input)).stream()
                        .filter(row -> (Long) row.get(1) > lower && (Long) row.get(1) <= upper)
                        .limit(limit).toList();
            }
            if (sql.startsWith("SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=?")) {
                queryKinds.add("admission");
                assertThat(parameters.get(2)).isEqualTo(RUN);
                Map<Object, Object> receipt = new HashMap<>();
                receipt.put("request_id", "request"); receipt.put("run_id", RUN); receipt.put("session_id", SESSION);
                receipt.put("input_position", 1L); receipt.put("accepted_at", Timestamp.from(NOW));
                receipt.put("projected_seq", 1L); receipt.put("settled_final_seq", 1L);
                receipt.put("terminal_kind", "COMPLETED"); receipt.put("settled_at", Timestamp.from(NOW));
                return List.of(receipt);
            }
            throw new AssertionError("Unexpected history SQL: " + sql);
        }

        private Map<Object, Object> fact(long position, DurableStore.Emission fact) {
            byte[] payload = fact.payload().bytes();
            Map<Object, Object> row = new HashMap<>();
            row.put(1, position); row.put(2, position == 1 ? "INPUT" : "EMISSION"); row.put(3, RUN);
            row.put(4, position == 1 ? null : 1L); row.put(5, null); row.put(6, fact.schema());
            row.put(7, payload); row.put(8, corruptDigest ? "wrong" : DurableDigests.sha256(payload));
            return row;
        }

        private ResultSet rows(List<Map<Object, Object>> values) {
            int[] index = {-1};
            return proxy(ResultSet.class, (ignored, method, args) -> switch (method.getName()) {
                case "next" -> ++index[0] < values.size();
                case "getObject", "getString", "getBytes", "getTimestamp" -> values.get(index[0]).get(args[0]);
                case "getLong" -> ((Number) values.get(index[0]).get(args[0])).longValue();
                case "close" -> null;
                default -> throw new AssertionError("Unexpected ResultSet call: " + method.getName());
            });
        }

        @Override public void close() { engine.close(); }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
