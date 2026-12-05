package io.github.ohyusu.longo.durable.evidence;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class PostgresModelAttemptObservationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant TIME = Instant.parse("2026-01-01T00:00:00Z");
    private static final ModelAttemptPolicy POLICY = new ModelAttemptPolicy("original", ModelAttemptPolicy.CostMode.STRICT,
            true, Duration.ofSeconds(5), 16, Set.of("retryable"));

    @Test
    void emptyObservationUsesOneOwnedRunLockedTransactionWithoutClockOrMutation() {
        var f = new Fixture();
        assertEquals(List.of(), f.store().observeCall("run", "call"));
        assertEquals(List.of("isolation", "durability", "lock:6:tenant:run", "attempts", "usage", "commit", "restore", "restore-isolation", "close"), f.events);
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, f.isolation);
        assertEquals(1, f.connections);
        assertEquals(2, f.resultsClosed);
        assertEquals(4, f.statementsClosed);
        assertEquals(0, f.rollbacks);
    }

    @Test
    void allSixteenContiguousAttemptsKeepTheirExactReservationAndDecisions() throws Exception {
        var f = new Fixture();
        for (int number = 1; number <= 16; number++) {
            var id = new ModelAttemptStore.Identity("run", "call", number);
            var outcome = number == 16 ? ModelAttemptStore.Outcome.UNKNOWN : ModelAttemptStore.Outcome.NO_USABLE_RESPONSE;
            f.add(attempt(id, outcome));
        }
        var values = f.store().observeCall("run", "call");
        assertEquals(16, values.size());
        for (int i = 0; i < 16; i++) {
            assertEquals(f.originals.get(i), values.get(i).attempt());
            assertEquals(List.of(), values.get(i).usageObservations());
        }
        assertThrows(UnsupportedOperationException.class, values::clear);
        assertEquals(ModelAttemptStore.Outcome.UNKNOWN, values.get(15).attempt().outcome());
    }

    @Test
    void lateConflictPartialAndKnownZeroUsageRemainSeparateImmutableFacts() throws Exception {
        var f = new Fixture();
        f.add(attempt(new ModelAttemptStore.Identity("run", "call", 1), ModelAttemptStore.Outcome.NO_USABLE_RESPONSE));
        var usages = List.of(ModelUsage.unreported(), ModelUsage.tokens(7, 2), new ModelUsage(7, 2, new BigDecimal("0.2")),
                new ModelUsage(7, 2, new BigDecimal("0.3")), ModelUsage.zero());
        for (var usage : usages) f.usage(1, "same-charge", usage);
        var first = f.store().observeCall("run", "call");
        assertEquals(usages.stream().map(x -> new ModelAttemptStore.UsageObservation("same-charge", x)).toList(), first.get(0).usageObservations());
        assertFalse(first.get(0).usageObservations().get(0).usage().costReported());
        assertTrue(first.get(0).usageObservations().get(4).usage().costReported());
        assertEquals(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE, first.get(0).attempt().outcome());
        assertTrue(first.get(0).attempt().response().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> first.get(0).usageObservations().clear());
        f.usage(1, "late-charge", ModelUsage.tokens(2, 1));
        assertEquals(5, first.get(0).usageObservations().size());
        assertEquals(6, f.store().observeCall("run", "call").get(0).usageObservations().size());
    }

    @Test
    void knownResponseAndOriginalFailureRetainTheirExactPayloads() throws Exception {
        var response = new ModelResponse(AgentMessage.assistant(MessageId.of("accepted"), "winner", List.of()),
                Optional.of("provider-accepted"), ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(2, 1), Map.of());
        var failure = new ModelAttemptStore.FailureDecision("retryable", TIME, Optional.of(TIME.plusSeconds(1)),
                Optional.of("provider-failure"), ModelUsage.unreported());
        var f = new Fixture();
        var knownFailure = new ModelAttemptStore.Attempt(reservation(new ModelAttemptStore.Identity("run", "call", 1)),
                ModelAttemptStore.Outcome.KNOWN_FAILURE, Optional.empty(), new BigDecimal("0.4"), Optional.empty(), Optional.of(failure));
        var knownResponse = new ModelAttemptStore.Attempt(reservation(new ModelAttemptStore.Identity("run", "call", 2)),
                ModelAttemptStore.Outcome.KNOWN_RESPONSE, Optional.of(response), new BigDecimal("0.4"), Optional.of(TIME), Optional.empty());
        f.add(knownFailure); f.add(knownResponse);
        var observed = f.store().observeCall("run", "call");
        assertEquals(knownFailure, observed.get(0).attempt());
        assertEquals(knownResponse, observed.get(1).attempt());
    }

    @Test
    void maximumRetainedPerChargeVersionsAreReturnedWithoutAggregationOrTruncation() throws Exception {
        var f = new Fixture(); f.add(attempt(new ModelAttemptStore.Identity("run", "call", 1), ModelAttemptStore.Outcome.OPEN));
        for (int charge = 0; charge < 256; charge++)
            for (int version = 0; version < 16; version++) f.usage(1, "charge-" + charge, ModelUsage.tokens(version, version));
        assertEquals(4096, f.store().observeCall("run", "call").get(0).usageObservations().size());
    }

    @Test
    void malformedUsageCapacityIsRejectedRatherThanTruncated() throws Exception {
        for (int kind = 0; kind < 3; kind++) {
            var f = new Fixture(); f.add(attempt(new ModelAttemptStore.Identity("run", "call", 1), ModelAttemptStore.Outcome.OPEN));
            if (kind == 0) for (int i = 0; i < 257; i++) f.usage(1, "charge-" + i, ModelUsage.zero());
            if (kind == 1) for (int i = 0; i < 17; i++) f.usage(1, "one-charge", ModelUsage.tokens(i, i));
            if (kind == 2) for (int i = 0; i < 4097; i++) f.usage(1, "charge-" + i / 16, ModelUsage.tokens(i % 16, 0));
            assertThrows(RuntimeException.class, () -> f.store().observeCall("run", "call"));
            assertEquals(1, f.rollbacks);
            assertFalse(f.events.contains("commit"));
        }
    }

    @Test
    void gapsDuplicatesExcessAttemptsAndMismatchedEmbeddedIdentityFailClosed() throws Exception {
        for (int kind = 0; kind < 5; kind++) {
            var f = new Fixture();
            f.add(attempt(new ModelAttemptStore.Identity(kind == 4 ? "other-run" : "run", "call", 1), ModelAttemptStore.Outcome.OPEN));
            if (kind == 0) f.attemptRows.get(0)[10] = 2;
            if (kind == 1) f.attemptRows.add(f.attemptRows.get(0));
            if (kind == 2) { f.add(attempt(new ModelAttemptStore.Identity("run", "call", 3), ModelAttemptStore.Outcome.OPEN)); }
            if (kind == 3) {
                for (int i=2;i<=16;i++) f.add(attempt(new ModelAttemptStore.Identity("run", "call", i), ModelAttemptStore.Outcome.OPEN));
                Object[] extra=f.attemptRows.get(0).clone();extra[10]=17;f.attemptRows.add(extra);
            }
            assertThrows(IllegalStateException.class, () -> f.store().observeCall("run", "call"));
            assertEquals(1, f.rollbacks);
        }
    }

    @Test
    void usageWithoutItsOriginalAttemptAndQueryFailureNeverBecomeAnEmptyOrZeroObservation() throws Exception {
        var orphan = new Fixture(); orphan.usage(1, "orphan", ModelUsage.zero());
        assertThrows(IllegalStateException.class, () -> orphan.store().observeCall("run", "call"));
        var unavailable = new Fixture(); unavailable.failUsage = new SQLException("original observation unavailable");
        var failure = assertThrows(IllegalStateException.class, () -> unavailable.store().observeCall("run", "call"));
        assertSame(unavailable.failUsage, failure.getCause());
        assertEquals(1, unavailable.rollbacks);
    }

    @Test
    void invalidRunOrCallIsRejectedBeforeBorrowingAnyConnection() {
        var f = new Fixture();
        for (String wrong : Arrays.asList(null, "", " ", "x".repeat(161))) {
            assertThrows(IllegalArgumentException.class, () -> f.store().observeCall(wrong, "call"));
            assertThrows(IllegalArgumentException.class, () -> f.store().observeCall("run", wrong));
        }
        assertEquals(0, f.connections);
    }

    private static ModelAttemptStore.Reservation reservation(ModelAttemptStore.Identity identity) {
        return new ModelAttemptStore.Reservation(identity, "a".repeat(64), POLICY,
                new ModelAttemptCost(new BigDecimal("0.4"), true), BigDecimal.TEN, TIME.plusSeconds(5));
    }
    private static ModelAttemptStore.Attempt attempt(ModelAttemptStore.Identity identity, ModelAttemptStore.Outcome outcome) {
        return new ModelAttemptStore.Attempt(reservation(identity), outcome, Optional.empty(), new BigDecimal("0.4"), Optional.empty(), Optional.empty());
    }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static final class Fixture {
        final List<Object[]> attemptRows = new ArrayList<>(), usageRows = new ArrayList<>();
        final List<ModelAttemptStore.Attempt> originals = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        int connections, resultsClosed, statementsClosed, rollbacks;
        int isolation = Connection.TRANSACTION_REPEATABLE_READ;
        boolean autoCommit = true, locked;
        SQLException failUsage;
        PostgresModelAttemptStore store() { return new PostgresModelAttemptStore(source(), "tenant", 7); }
        void add(ModelAttemptStore.Attempt value) throws Exception {
            var encoder = PostgresModelAttemptStore.class.getDeclaredMethod("encode", ModelAttemptStore.Reservation.class);
            encoder.setAccessible(true);
            byte[] reservation = (byte[]) encoder.invoke(store(), value.reservation());
            var failure = value.failure();
            originals.add(value);
            attemptRows.add(new Object[]{reservation, value.outcome().name(),
                    value.response().map(x -> JSON.writeValueAsBytes(AgentObservationCodec.encodeResponse(x))).orElse(null), value.decisionCost(),
                    value.acceptedAt().map(Timestamp::from).orElse(null), failure.map(ModelAttemptStore.FailureDecision::errorCode).orElse(null),
                    failure.flatMap(ModelAttemptStore.FailureDecision::retryNotBefore).map(Timestamp::from).orElse(null),
                    failure.map(ModelAttemptStore.FailureDecision::observedAt).map(Timestamp::from).orElse(null),
                    failure.flatMap(ModelAttemptStore.FailureDecision::providerResponseId).orElse(null),
                    failure.map(x -> JSON.writeValueAsBytes(AgentObservationCodec.encodeUsage(x.usage()))).orElse(null),
                    value.reservation().identity().number()});
        }
        void usage(int number, String charge, ModelUsage usage) {
            usageRows.add(new Object[]{number, charge, JSON.writeValueAsBytes(AgentObservationCodec.encodeUsage(usage))});
        }
        DataSource source() {
            return proxy(DataSource.class, (instance, method, args) -> {
                if (!method.getName().equals("getConnection")) throw new AssertionError(method.getName());
                connections++;
                return proxy(Connection.class, (connection, call, values) -> switch(call.getName()) {
                    case "getAutoCommit" -> autoCommit;
                    case "getTransactionIsolation" -> isolation;
                    case "setTransactionIsolation" -> {
                        assertTrue(autoCommit, "Isolation must be selected before BEGIN or after a resolved transaction");
                        isolation = (int) values[0];
                        events.add(isolation == Connection.TRANSACTION_READ_COMMITTED ? "isolation" : "restore-isolation");
                        yield null;
                    }
                    case "setAutoCommit" -> { autoCommit=(boolean)values[0]; if(autoCommit)events.add("restore"); yield null; }
                    case "prepareStatement" -> statement((String)values[0]);
                    case "commit" -> { events.add("commit"); yield null; }
                    case "rollback" -> { rollbacks++; events.add("rollback"); yield null; }
                    case "close" -> { events.add("close"); yield null; }
                    default -> throw new AssertionError("Unexpected connection operation: " + call.getName());
                });
            });
        }
        PreparedStatement statement(String sql) {
            if (!sql.startsWith("SELECT "))
                throw new AssertionError("Observation must not write: " + sql);
            Map<Integer,Object> parameters = new HashMap<>();
            return proxy(PreparedStatement.class, (instance, method, args) -> switch(method.getName()) {
                case "setQueryTimeout" -> { assertEquals(7,args[0]);yield null; }
                case "setString" -> { parameters.put((Integer)args[0],args[1]);yield null; }
                case "execute" -> {
                    assertFalse(autoCommit);
                    if(sql.startsWith("SELECT set_config('synchronous_commit'")) {
                        assertEquals(Connection.TRANSACTION_READ_COMMITTED, isolation);
                        events.add("durability");
                    }
                    else {
                        assertEquals("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",sql);
                        assertEquals("6:tenant:run",parameters.get(1));locked=true;events.add("lock:"+parameters.get(1));
                    }
                    yield false;
                }
                case "executeQuery" -> {
                    assertFalse(autoCommit);assertTrue(locked);assertEquals(Map.of(1,"tenant",2,"run",3,"call"),parameters);
                    boolean usage=sql.contains("FROM cfa_model_usage_evidence");
                    assertTrue(sql.contains("WHERE tenant=? AND run_id=? AND call_id=?"));
                    if(usage) {events.add("usage");if(failUsage!=null)throw failUsage;assertTrue(sql.endsWith("LIMIT 65537"));}
                    else {events.add("attempts");assertTrue(sql.endsWith("ORDER BY attempt_no LIMIT 17"));}
                    yield rows(usage?usageRows:attemptRows);
                }
                case "close" -> {statementsClosed++;yield null;}
                default -> throw new AssertionError("Unexpected statement operation: "+method.getName());
            });
        }
        ResultSet rows(List<Object[]> values) {
            int[] index={-1};
            return proxy(ResultSet.class,(instance,method,args)->switch(method.getName()) {
                case "next" -> ++index[0]<values.size();
                case "getBytes","getString","getBigDecimal","getTimestamp","getInt" -> values.get(index[0])[(Integer)args[0]-1];
                case "close" -> {resultsClosed++;yield null;}
                default -> throw new AssertionError("Unexpected result operation: "+method.getName());
            });
        }
    }
}
