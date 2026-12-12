package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class ManagedUsageProjectionConformanceTest {
    private static DataSource database;
    private static final ModelAttemptPolicy POLICY = new ModelAttemptPolicy("measured",
            ModelAttemptPolicy.CostMode.STRICT, false, Duration.ofSeconds(60), 2, Set.of("retry"));

    @BeforeAll static void migrate() {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
    }

    @Test void managedReservationReadsTheSameNumberOfStatementsAcrossOneEightAndThirtyTwoCalls() throws Exception {
        var queries = new ArrayList<String>();
        var run = UUID.randomUUID().toString();
        var ledger = PostgresModelAttemptStore.managed(recording(queries), UUID.randomUUID().toString(), 20);
        var limits = RunLimits.builder().maxProviderTurns(40).maxCost(BigDecimal.TEN).build();
        var deadline = bind(ledger, run, limits);
        int checks = 0;
        for (int i = 1; i <= 32; i++) {
            var reservation = reserve(run, i, "0.1", deadline);
            queries.clear();
            assertThat(ledger.reserve(reservation)).isTrue();
            if (i == 1) checks = queries.size();
            assertThat(queries).hasSize(checks);
            assertThat(queries.stream().filter(q -> q.contains("FROM cfa_model_attempt") && q.contains("ORDER BY call_id")))
                    .singleElement().satisfies(q -> assertThat(q).doesNotContain("response"));
            assertThat(queries.stream().filter(q -> q.contains("FROM cfa_model_usage_evidence"))).hasSize(1);
            ledger.fail(reservation.identity(), Optional.of("known"), Duration.ZERO,
                    Optional.of("response"), new ModelUsage(1, 1, new BigDecimal("0.1")));
        }
        assertThat(ledger.usage(run).observedCost()).isEqualByComparingTo("3.2");
    }

    @Test void lowerCompleteVersionDoesNotEraseAnEarlierPartialOverrun() throws Exception {
        var run = UUID.randomUUID().toString();
        var ledger = PostgresModelAttemptStore.managed(database, UUID.randomUUID().toString(), 20);
        var deadline = bind(ledger, run, RunLimits.builder().maxCost(BigDecimal.TEN).build());
        var first = reserve(run, 1, "4", deadline);
        assertThat(ledger.reserve(first)).isTrue();
        var failed = ledger.fail(first.identity(), Optional.of("retry"), Duration.ZERO,
                Optional.of("charge"), new ModelUsage(1, 1, new BigDecimal("12"), true, true, false));
        assertThat(failed.failure().orElseThrow().retryNotBefore()).isEmpty();
        ledger.recordUsage(first.identity(), "charge", new ModelUsage(1, 1, new BigDecimal("3")));
        var view = ledger.usage(run);
        assertThat(view.observedCost()).isEqualByComparingTo("12");
        assertThat(view.conflictingCharges()).isTrue();
        assertThat(view.billingSettled()).isFalse();
        assertThatThrownBy(() -> ledger.reserve(reserve(run, 2, "4", deadline)))
                .isInstanceOfSatisfying(ModelExecutionException.class, e -> assertThat(e.errorCode()).isEqualTo("budget.cost"));
    }

    private static Instant bind(PostgresModelAttemptStore ledger, String run, RunLimits limits) throws Exception {
        Instant deadline = Instant.now().plusSeconds(180);
        try (var c = database.getConnection()) {
            c.setAutoCommit(false);
            ledger.bindRun(c, run, UUID.randomUUID().toString(), limits, deadline);
            c.commit();
        }
        return deadline;
    }

    private static ModelAttemptStore.Reservation reserve(String run, int call, String cost, Instant deadline) {
        return new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity(run, "call-" + call, 1),
                "a".repeat(64), POLICY, new ModelAttemptCost(new BigDecimal(cost), true), BigDecimal.TEN, deadline);
    }

    private static DataSource recording(List<String> queries) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
                    var result = invoke(database, method, args);
                    if (!(result instanceof Connection c)) return result;
                    return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (unused, operation, arguments) -> {
                                if (operation.getName().equals("prepareStatement")) queries.add((String) arguments[0]);
                                return invoke(c, operation, arguments);
                            });
                });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }
}
