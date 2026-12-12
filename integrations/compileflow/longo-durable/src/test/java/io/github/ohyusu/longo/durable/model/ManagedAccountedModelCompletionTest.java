package io.github.ohyusu.longo.durable.model;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.durable.evidence.FirstReservationScans;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.*;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Real Managed/Accounted owners over a transactional JDBC fixture; no private model replacement. */
class ManagedAccountedModelCompletionTest {
    private static final ModelRequest REQUEST = new ModelRequest(
            List.of(AgentMessage.user(MessageId.of("question"), "question")), List.of(), Map.of());
    private static final ModelResponse RESPONSE = new ModelResponse(
            AgentMessage.assistant(MessageId.of("answer"), "answer", List.of()), Optional.of("physical-response"),
            ModelResponseStatus.COMPLETE, "stop", new ModelUsage(1, 1, new BigDecimal("0.05")), Map.of());

    static Stream<Arguments> selectionFailures() {
        return Stream.of(Arguments.of(false, false), Arguments.of(false, true),
                Arguments.of(true, false), Arguments.of(true, true));
    }

    @ParameterizedTest
    @MethodSource("selectionFailures")
    void selectionFailureCompletesTheManagedFutureWithoutBypassingLogicalAcceptance(
            boolean knownFailure, boolean fatal) throws Exception {
        Throwable failure = fatal ? new AssertionError("logical selection unavailable")
                : new IllegalStateException("logical selection unavailable");
        Fixture f = new Fixture(Phase.SELECTION, failure, false);
        CompletableFuture<ModelResponse> result = f.model.generate(REQUEST, f.context, ignored -> {}).toCompletableFuture();
        assertFalse(result.isDone());
        if (knownFailure) {
            f.provider.completeExceptionally(new ModelExecutionException(
                    ModelFailureKind.KNOWN_FAILURE, "known-provider-failure", "known-provider-failure", null, Optional.empty()));
        } else {
            f.provider.complete(RESPONSE);
        }

        assertTrue(f.failureDelivered, "The failure must occur after the original physical transaction commits");
        assertTrue(result.isDone(), "A selection callback failure must settle its own public future");
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(1, f.providerCalls.get());
        assertEquals(1, f.reservations);
        assertEquals(0, f.logicalWrites, "A physical fact must not become logical acceptance after selection fails");
        var physical = f.store.find(new ModelAttemptStore.Identity("run", "call", 1)).orElseThrow();
        if (knownFailure) {
            assertEquals(ModelAttemptStore.Outcome.KNOWN_FAILURE, physical.outcome());
            assertEquals("known-provider-failure", physical.failure().orElseThrow().errorCode());
        } else {
            assertEquals(ModelAttemptStore.Outcome.KNOWN_RESPONSE, physical.outcome());
            assertEquals(RESPONSE, physical.response().orElseThrow());
        }
    }

    @Test
    void responseCommitAcknowledgementErrorCompletesTheAccountedFutureAndPreservesTheReceipt() throws Exception {
        AssertionError failure = new AssertionError("response commit acknowledgement lost");
        Fixture f = new Fixture(Phase.PHYSICAL_COMMIT, failure, false);
        CompletableFuture<ModelResponse> result = f.accounted.generate(REQUEST, f.context, ignored -> {}).toCompletableFuture();
        f.provider.complete(RESPONSE);

        assertTrue(f.failureDelivered);
        assertTrue(result.isDone(), "Accounted callback failure must not leave the original logical future pending");
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(RESPONSE, f.store.find(new ModelAttemptStore.Identity("run", "call", 1))
                .orElseThrow().response().orElseThrow());
        assertEquals(1, f.providerCalls.get());
        assertEquals(1, f.reservations);
        assertEquals(1, f.aborts, "Uncertain commit must discard its connection");
        assertEquals(0, f.logicalWrites);
    }

    @Test
    void windowCommitAcknowledgementErrorCompletesTheScheduledAccountedFuture() throws Exception {
        AssertionError failure = new AssertionError("window commit acknowledgement lost");
        Fixture f = new Fixture(Phase.WINDOW_COMMIT, failure, true);
        CompletableFuture<ModelResponse> result = f.accounted.generate(REQUEST, f.context, ignored -> {}).toCompletableFuture();

        ExecutionException completed = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
        assertSame(failure, completed.getCause());
        assertTrue(f.failureDelivered);
        assertEquals(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE,
                f.store.find(new ModelAttemptStore.Identity("run", "call", 1)).orElseThrow().outcome());
        assertEquals(1, f.providerCalls.get(), "An accounting error must not start another physical attempt");
        assertEquals(1, f.reservations);
        assertEquals(1, f.aborts);
        assertEquals(0, f.logicalWrites);
        assertFalse(f.provider.isDone(), "This path is the scheduled original response-window decision");
    }

    private enum Phase { SELECTION, PHYSICAL_COMMIT, WINDOW_COMMIT }

    private static final class Fixture {
        final CompletableFuture<ModelResponse> provider = new CompletableFuture<>();
        final FirstReservationScans scans = new FirstReservationScans("tenant", "run");
        final AtomicInteger providerCalls = new AtomicInteger();
        final Phase phase;
        final Throwable failure;
        final ModelCallContext context = new ModelCallContext(RunId.of("run"), TurnId.of("call"),
                Instant.now().plusSeconds(30), () -> false, Optional.empty(),
                RunLimits.builder().maxCost(BigDecimal.TEN).build());
        final PostgresModelAttemptStore store;
        final AgentModel model;
        final AccountedAgentModel accounted;
        volatile Object[] budget, attempt;
        volatile boolean failureDelivered;
        int reservations, logicalWrites, aborts;

        Fixture(Phase phase, Throwable failure, boolean generationOnly) throws Exception {
            this.phase = phase;
            this.failure = failure;
            DataSource source = proxy(DataSource.class, (instance, method, args) -> {
                if (!method.getName().equals("getConnection")) throw new AssertionError(method.getName());
                return connection();
            });
            store = PostgresModelAttemptStore.managed(source, "tenant", 5);
            try (Connection connection = source.getConnection()) {
                connection.setAutoCommit(false);
                store.bindRun(connection, "run", "00000000-0000-0000-0000-000000000001",
                        context.runLimits(), context.deadline());
                connection.commit();
                connection.setAutoCommit(true);
            }
            AgentModel raw = new AgentModel() {
                public String id() { return "model"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext call,
                        Consumer<ModelStreamEvent> sink) {
                    providerCalls.incrementAndGet();
                    assertEquals(1, reservations, "The real accounting store must reserve before Provider entry");
                    return provider;
                }
            };
            ModelAttemptPolicy policy = new ModelAttemptPolicy("original", ModelAttemptPolicy.CostMode.STRICT,
                    generationOnly, generationOnly ? Duration.ofMillis(200) : Duration.ofSeconds(5), 1, Set.of());
            accounted = new AccountedAgentModel(raw, store, policy,
                    ignored -> new ModelAttemptCost(new BigDecimal("0.1"), true), Clock.systemUTC());
            model = ManagedAccountedModels.bind(raw, ContributionIdentity.of("provider", "1"), "a".repeat(64),
                    policy, ignored -> new ModelAttemptCost(new BigDecimal("0.1"), true), store, Clock.systemUTC(),
                    EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(10), Duration.ofSeconds(20))).model().model();
        }

        Connection connection() {
            class Transaction implements InvocationHandler {
                boolean autoCommit = true;
                int isolation = Connection.TRANSACTION_READ_COMMITTED;
                Object[] pendingBudget, pendingAttempt;
                String decision;
                public Object invoke(Object instance, Method method, Object[] args) throws Throwable {
                    return switch (method.getName()) {
                        case "getAutoCommit" -> autoCommit;
                        case "getTransactionIsolation" -> isolation;
                        case "setTransactionIsolation" -> { isolation = (int) args[0]; yield null; }
                        case "setAutoCommit" -> {
                            autoCommit = (boolean) args[0];
                            if (!autoCommit) {
                                pendingBudget = budget;
                                pendingAttempt = attempt == null ? null : attempt.clone();
                                decision = null;
                            }
                            yield null;
                        }
                        case "prepareStatement" -> statement((String) args[0]);
                        case "commit" -> {
                            budget = pendingBudget;
                            attempt = pendingAttempt;
                            if (!failureDelivered && decision != null
                                    && (phase == Phase.PHYSICAL_COMMIT && decision.equals("KNOWN_RESPONSE")
                                        || phase == Phase.WINDOW_COMMIT && decision.equals("NO_USABLE_RESPONSE"))) {
                                failureDelivered = true;
                                throw failure; // State committed; acknowledgement is unavailable.
                            }
                            yield null;
                        }
                        case "rollback" -> { pendingBudget = budget; pendingAttempt = attempt; yield null; }
                        case "abort" -> { aborts++; yield null; }
                        case "close" -> null;
                        default -> throw new AssertionError("Unexpected connection operation: " + method.getName());
                    };
                }

                PreparedStatement statement(String sql) {
                    Map<Integer, Object> parameters = new HashMap<>();
                    return proxy(PreparedStatement.class, (instance, method, args) -> switch (method.getName()) {
                        case "setString", "setBytes", "setInt", "setBigDecimal", "setTimestamp" -> {
                            parameters.put((Integer) args[0], args[1]); yield null;
                        }
                        case "setQueryTimeout", "close" -> null;
                        case "setFetchSize" -> {
                            assertFalse(autoCommit);
                            scans.fetchSize(sql, (int) args[0]);
                            yield null;
                        }
                        case "execute" -> {
                            assertFalse(autoCommit);
                            assertTrue(sql.startsWith("SELECT set_config('synchronous_commit'")
                                    || sql.equals("SELECT pg_advisory_xact_lock(hashtextextended(?,0))"), sql);
                            yield false;
                        }
                        case "executeQuery" -> {
                            if (scans.matches(sql, parameters)) {
                                assertFalse(autoCommit);
                                assertNull(pendingAttempt);
                                assertEquals(0, reservations);
                                yield row(null);
                            }
                            yield query(sql);
                        }
                        case "executeUpdate" -> {
                            assertFalse(autoCommit);
                            if (sql.startsWith("INSERT INTO cfa_model_run_budget(")) {
                                pendingBudget = new Object[] {parameters.get(3), parameters.get(4), parameters.get(5), parameters.get(6)};
                            } else if (sql.startsWith("INSERT INTO cfa_model_attempt(")) {
                                scans.assertComplete();
                                reservations++;
                                pendingAttempt = new Object[] {parameters.get(5), "OPEN", null, parameters.get(6),
                                        null, null, null, null, null, null};
                            } else if (sql.startsWith("UPDATE cfa_model_attempt SET ")) {
                                decision = (String) parameters.get(1);
                                for (int column = 1; column <= 9; column++) pendingAttempt[column] = parameters.get(column);
                            } else if (!sql.startsWith("INSERT INTO cfa_model_usage_evidence(")) {
                                if (sql.startsWith("INSERT INTO cfa_model_logical_result(")) logicalWrites++;
                                throw new AssertionError("Unexpected write: " + sql);
                            }
                            yield 1;
                        }
                        default -> throw new AssertionError("Unexpected statement operation: " + method.getName());
                    });
                }

                ResultSet query(String sql) throws Throwable {
                    assertFalse(autoCommit);
                    if (sql.startsWith("SELECT admission_ref,limits,limits_digest,deadline ")) return row(pendingBudget);
                    if (sql.startsWith("SELECT reservation,outcome,response,")) return row(pendingAttempt);
                    if (sql.startsWith("SELECT request_binding,response,response_digest,")) {
                        if (!failureDelivered && phase == Phase.SELECTION && attempt != null
                                && !attempt[1].equals("OPEN")) {
                            failureDelivered = true;
                            throw failure;
                        }
                        return row(null);
                    }
                    if (sql.equals("SELECT clock_timestamp()")) return row(new Object[] {Timestamp.from(Instant.now())});
                    if (sql.startsWith("SELECT count(DISTINCT call_id),count(*) FILTER")) return row(new Object[] {0L, 0L});
                    if (sql.startsWith("SELECT count(*), COALESCE(sum(decision_cost),0)")) return row(new Object[] {0L, BigDecimal.ZERO, null, null});
                    if (sql.startsWith("SELECT count(*),count(DISTINCT charge_id),")) return row(new Object[] {0L, 0L, 0L, 0L});
                    if (sql.startsWith("SELECT 1 FROM cfa_model_attempt ")
                            || sql.startsWith("SELECT call_id,output_characters FROM cfa_model_logical_result ")) return row(null);
                    throw new AssertionError("Unexpected query: " + sql);
                }
            }
            return proxy(Connection.class, new Transaction());
        }
    }

    private static ResultSet row(Object[] values) {
        int[] next = {0};
        return proxy(ResultSet.class, (instance, method, args) -> switch (method.getName()) {
            case "next" -> values != null && next[0]++ == 0;
            case "getString", "getBytes", "getBigDecimal", "getTimestamp" -> values[(Integer) args[0] - 1];
            case "getLong" -> ((Number) values[(Integer) args[0] - 1]).longValue();
            case "close" -> null;
            default -> throw new AssertionError("Unexpected result operation: " + method.getName());
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
