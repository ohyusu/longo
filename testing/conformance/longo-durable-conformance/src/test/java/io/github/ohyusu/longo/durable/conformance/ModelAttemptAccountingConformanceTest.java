package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import io.github.ohyusu.longo.core.model.ModelRequestIdentity;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import java.lang.reflect.Proxy;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.TreeMap;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.core.model.ModelAttemptBudgetException;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Real PostgreSQL budget serialization, response races and native CF execution.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class ModelAttemptAccountingConformanceTest {
    private static DataSource database;

    @BeforeAll
    static void schema() {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
    }

    @ParameterizedTest
    @EnumSource(ModelAttemptPolicy.CostMode.class)
    void managedFailureSelectionRetainsOriginalChargeAndReplaysTheAccountedCode(ModelAttemptPolicy.CostMode mode)
            throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = PostgresModelAttemptStore.managed(database, tenant, 5);
        var context = new ModelCallContext(RunId.of(run), TurnId.of("call"), Instant.now().plusSeconds(60),
                () -> false, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
        try (Connection connection = database.getConnection()) {
            connection.setAutoCommit(false);
            store.bindRun(connection, run, UUID.randomUUID().toString(), context.runLimits(), context.deadline());
            connection.commit();
        }
        var calls = new AtomicInteger();
        var usage = new ModelUsage(7, 3, new BigDecimal("0.30"));
        var provider = model(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "BAD_REQUEST", "Provider declined", null, Optional.of("provider-receipt"), Optional.empty(), usage));
        });
        var policy = new ModelAttemptPolicy("metered", mode, false, Duration.ofSeconds(5), 1, Set.of());
        var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "go")), List.of(), Map.of());
        Function<PostgresModelAttemptStore, AgentModel> bind = ledger -> ManagedAccountedModels.bind(provider,
                ContributionIdentity.of("provider", "1"), "a".repeat(64), policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.20"), true), ledger, Clock.systemUTC(),
                EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(10), Duration.ofSeconds(20))).model().model();
        String expected = mode == ModelAttemptPolicy.CostMode.STRICT ? "MODEL_COST_BOUND_VIOLATED" : "BAD_REQUEST";
        for (var ledger : List.of(store, PostgresModelAttemptStore.managed(database, tenant, 5))) {
            assertThatThrownBy(() -> bind.apply(ledger).generate(request, context, event -> {}).toCompletableFuture().join())
                    .cause().isInstanceOfSatisfying(ModelExecutionException.class, error -> {
                        assertThat(error.errorCode()).isEqualTo(expected);
                        assertThat(error.providerResponseId()).contains("provider-receipt");
                        assertThat(error.usage()).isEqualTo(usage);
                    });
            var failure = ledger.observeCall(run, "call").get(0).attempt().failure().orElseThrow();
            assertThat(failure.errorCode()).isEqualTo("BAD_REQUEST");
            var selected = ledger.selectedOutcome(ModelRequestIdentity.digest(provider.id(), policy.identity(), request),
                    context).orElseThrow();
            assertThat(selected.observedAt()).isEqualTo(failure.observedAt());
            assertThat(selected.failureCode()).contains(expected);
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void terminalFailureIdentityAndUsageSurviveStoreReconstruction() {
        for (boolean costReported : new boolean[] {false, true}) {
            String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
            var store = new PostgresModelAttemptStore(database, tenant, 5);
            var reservation = reservation(run, "call", "0.4", Instant.now().plusSeconds(5));
            store.reserve(reservation);
            ModelUsage usage = costReported ? new ModelUsage(7, 3, new BigDecimal("0.15")) : ModelUsage.tokens(7, 3);
            var failed = store.fail(reservation.identity(), Optional.of("provider-failed"), Duration.ZERO,
                    Optional.of("response-failed"), usage);
            var reopened = new PostgresModelAttemptStore(database, tenant, 5);
            assertThat(reopened.find(reservation.identity())).contains(failed);
            assertThat(failed.failure().orElseThrow().providerResponseId()).contains("response-failed");
            assertThat(failed.failure().orElseThrow().usage()).isEqualTo(usage);
            assertThat(reopened.usage(run).decisionCost()).isEqualByComparingTo(costReported ? "0.15" : "0.4");
            assertThat(reopened.usage(run).billingSettled()).isEqualTo(costReported);
            assertThat(reopened.fail(reservation.identity(), Optional.of("late-conflict"), Duration.ZERO,
                    Optional.of("late"), ModelUsage.zero()))
                .isEqualTo(failed);
            assertThat(reopened.find(reservation.identity())).contains(failed);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replayRecognizesLegacyChargeAtVersionLimit(boolean withResponse) throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(database, tenant, 5);
        var reservation = reservation(run, "call", "0.4", Instant.now().plusSeconds(30));
        assertThat(store.reserve(reservation)).isTrue();
        var id = reservation.identity();
        var response = answer("charge", "0.2");
        var usage = response.usage();
        for (int i = 0; i < 15; i++) {
            store.recordUsage(id, "charge", ModelUsage.tokens(i, 0));
        }

        var json = JsonMapper.builder().build();
        var reversed = new TreeMap<String, Object>(Comparator.reverseOrder());
        reversed.putAll(AgentObservationCodec.encodeUsage(usage));
        byte[] oldUsage = json.writeValueAsBytes(reversed);
        reversed.clear();
        reversed.putAll(AgentObservationCodec.encodeResponse(response));
        byte[] oldResponse = withResponse ? json.writeValueAsBytes(reversed) : null;
        var hash = MessageDigest.getInstance("SHA-256");
        hash.update(oldUsage);
        if (withResponse) hash.update(oldResponse);
        try (var connection = database.getConnection();
                var insert = connection.prepareStatement(
                        "INSERT INTO cfa_model_usage_evidence(tenant,run_id,call_id,attempt_no,charge_id,digest,usage,response) "
                                + "VALUES (?,?,?,1,'charge',?,?,?)")) {
            insert.setString(1, tenant);
            insert.setString(2, run);
            insert.setString(3, id.callId());
            insert.setString(4, HexFormat.of().formatHex(hash.digest()));
            insert.setBytes(5, oldUsage);
            insert.setBytes(6, oldResponse);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }

        var reopened = new PostgresModelAttemptStore(database, tenant, 5);
        if (withResponse) {
            assertThat(reopened.respond(id, response).response()).contains(response);
            var different = new ModelResponse(response.message(), response.providerResponseId(), response.status(),
                    "next", usage, response.metadata());
            assertThatThrownBy(() -> reopened.respond(id, different))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("bound exhausted");
        } else {
            reopened.recordUsage(id, "charge", usage);
            assertThatThrownBy(() -> reopened.respond(id, response))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("bound exhausted");
        }
        assertThat(reopened.observeCall(run, id.callId()).get(0).usageObservations()).hasSize(16);
        assertThatThrownBy(() -> reopened.recordUsage(id, "charge", ModelUsage.tokens(20, 0)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("bound exhausted");
    }

    @Test
    void newChargeHashesCanonicalUsageAndNestedResponseBytes() throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(database, tenant, 5);
        var reservation = reservation(run, "call", "0.4", Instant.now().plusSeconds(30));
        assertThat(store.reserve(reservation)).isTrue();
        var response = answer("charge", "0.2");
        store.respond(reservation.identity(), response);
        var writer = JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
        byte[] usage = writer.writeValueAsBytes(AgentObservationCodec.encodeUsage(response.usage()));
        byte[] result = writer.writeValueAsBytes(AgentObservationCodec.encodeResponse(response));
        var hash = MessageDigest.getInstance("SHA-256");
        hash.update(usage);
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT digest,usage,response FROM cfa_model_usage_evidence WHERE tenant=? AND run_id=?")) {
            query.setString(1, tenant);
            query.setString(2, run);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo(HexFormat.of().formatHex(hash.digest(result)));
                assertThat(row.getBytes(2)).containsExactly(usage);
                assertThat(row.getBytes(3)).containsExactly(result);
                assertThat(row.next()).isFalse();
            }
        }
    }

    @Test
    void cancellationBeforeDispatchStaysTerminalWhenTheSameProviderErrorIsRetryable() {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(database, tenant, 5);
        var reopened = new PostgresModelAttemptStore(database, tenant, 5);
        String code = "MODEL_ATTEMPT_CANCELLED";
        var policy = new ModelAttemptPolicy("cancel-retry", ModelAttemptPolicy.CostMode.STRICT, true,
                Duration.ofSeconds(30), 2, Set.of(code));
        var cost = new ModelAttemptCost(new BigDecimal("0.2"), true);
        var deadline = Instant.now().plusSeconds(30);
        for (String call : List.of("cancelled-before-dispatch", "provider-failed")) {
            var first = new ModelAttemptStore.Identity(run, call, 1);
            assertThat(store.reserve(new ModelAttemptStore.Reservation(first, "a".repeat(64), policy, cost,
                    BigDecimal.ONE, deadline))).isTrue();
            boolean preDispatch = call.equals("cancelled-before-dispatch");
            if (preDispatch) {
                store.cancelBeforeDispatch(first);
            } else {
                store.fail(first, Optional.of(code), Duration.ZERO, Optional.empty(), ModelUsage.zero());
            }
            var attempt = reopened.find(first).orElseThrow();
            assertThat(attempt.outcome()).isEqualTo(ModelAttemptStore.Outcome.KNOWN_FAILURE);
            var failure = attempt.failure().orElseThrow();
            assertThat(failure.errorCode()).isEqualTo(code);
            assertThat(failure.usage()).isEqualTo(ModelUsage.zero());
            var second = new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity(run, call, 2),
                    "a".repeat(64), policy, cost, BigDecimal.ONE, deadline);
            if (preDispatch) {
                assertThat(failure.retryNotBefore()).isEmpty();
                assertThatThrownBy(() -> reopened.reserve(second)).isInstanceOf(IllegalStateException.class);
                assertThat(reopened.find(second.identity())).isEmpty();
            } else {
                assertThat(failure.retryNotBefore()).isPresent();
                assertThat(reopened.reserve(second)).isTrue();
            }
        }
    }

    @Test
    void concurrentReservationsCannotOverspendAndScopeDoesNotLeak() throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var first = new PostgresModelAttemptStore(database, tenant, 5);
        var second = new PostgresModelAttemptStore(database, tenant, 5);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {
                barrier.await();
                return reserve(first, reservation(run, "a", "0.7", Instant.now().plusSeconds(5)));
            });
            var b = pool.submit(() -> {
                barrier.await();
                return reserve(second, reservation(run, "b", "0.7", Instant.now().plusSeconds(5)));
            });
            assertThat((a.get() ? 1 : 0) + (b.get() ? 1 : 0)).isEqualTo(1);
            assertThat(first.usage(run).decisionCost()).isEqualByComparingTo("0.7");
            var other = new PostgresModelAttemptStore(database, tenant + "-other", 5);
            assertThat(other.usage(run).decisionCost()).isEqualByComparingTo("0");
            assertThat(other.reserve(reservation(run, "a", "0.7", Instant.now().plusSeconds(5)))).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void responseWindowAndResultRaceHaveOnePersistentWinner() throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(database, tenant, 5);
        var r = reserveAndAwaitResponseDeadline(store, run);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {
                barrier.await();
                return store.respond(r.identity(), answer("known", "0.2"));
            });
            var b = pool.submit(() -> {
                barrier.await();
                return new PostgresModelAttemptStore(database, tenant, 5).closeWindow(r.identity());
            });
            assertThat(a.get().outcome()).isEqualTo(b.get().outcome());
            var decided = new PostgresModelAttemptStore(database, tenant, 5).find(r.identity()).orElseThrow();
            assertThat(decided.outcome())
                .isIn(ModelAttemptStore.Outcome.KNOWN_RESPONSE, ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
            assertThat(store.respond(r.identity(), answer("late", "0.3")).outcome()).isEqualTo(decided.outcome());
            assertThat(store.find(r.identity()).orElseThrow().decisionCost()).isEqualByComparingTo(decided.decisionCost());
        } finally {
            pool.shutdownNow();
        }
        try (var connection = database.getConnection();
                var update = connection.prepareStatement(
                        "UPDATE cfa_model_attempt SET outcome='OPEN',response=NULL WHERE tenant=? AND run_id=?")) {
            update.setString(1, tenant);
            update.setString(2, run);
            assertThatThrownBy(update::executeUpdate).isInstanceOf(SQLException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void terminalModelEvidenceCommitsWhilePreviewDeliveryIsBlocked(boolean fails) throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var ledger = new PostgresModelAttemptStore(database, tenant, 5);
        var recovery = new PostgresModelAttemptStore(database, tenant, 5);
        var id = new ModelAttemptStore.Identity(run, "call", 1);
        var previewEntered = new CountDownLatch(1);
        var releasePreview = new CountDownLatch(1);
        var events = new AtomicReference<Consumer<ModelStreamEvent>>();
        var physical = new CompletableFuture<ModelResponse>();
        var answer = answer("accepted-original", "0.2");
        var provider = new AgentModel() {
            public String id() { return "preview-isolation"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                events.set(sink);
                return physical;
            }
        };
        var policy = new ModelAttemptPolicy("preview-isolation", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofSeconds(30), 1, Set.of());
        var accounted = new AccountedAgentModel(provider, ledger, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), Clock.systemUTC());
        var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "go")), List.of(), Map.of());
        var context = new ModelCallContext(RunId.of(run), TurnId.of("call"),
                Instant.now().plusSeconds(60), () -> false, Optional.empty(),
                RunLimits.builder().maxCost(BigDecimal.ONE).build());
        var logical = accounted.generate(request, context, event -> {
            if (event instanceof ModelStreamEvent.OutputTextDelta) {
                previewEntered.countDown();
                try {
                    assertThat(releasePreview.await(12, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
        }).toCompletableFuture();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var preview = pool.submit(() -> events.get().accept(new ModelStreamEvent.OutputTextDelta("preview")));
            assertThat(previewEntered.await(3, TimeUnit.SECONDS)).isTrue();
            var completion = pool.submit(() -> fails
                    ? physical.completeExceptionally(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                            "provider-rejected", "original failure", null, answer.providerResponseId(),
                            Optional.empty(), answer.usage()))
                    : physical.complete(answer));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            var winner = recovery.find(id).orElseThrow();
            while (winner.outcome() == ModelAttemptStore.Outcome.OPEN && System.nanoTime() < deadline) {
                Thread.sleep(20);
                winner = recovery.find(id).orElseThrow();
            }
            assertThat(winner.outcome()).as("independent database connection observes committed terminal evidence")
                    .isEqualTo(fails ? ModelAttemptStore.Outcome.KNOWN_FAILURE : ModelAttemptStore.Outcome.KNOWN_RESPONSE);
            assertThat(recovery.closeWindow(id)).isEqualTo(winner);
            assertThat(recovery.usage(run).observedCost()).isEqualByComparingTo("0.2");
            assertThat(recovery.usage(run).decisionCost()).isEqualByComparingTo("0.2");
            assertThat(logical).isNotDone();
            releasePreview.countDown();
            preview.get(5, TimeUnit.SECONDS);
            assertThat(completion.get(5, TimeUnit.SECONDS)).isTrue();
            if (fails) {
                assertThatThrownBy(() -> logical.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(ModelExecutionException.class)
                        .satisfies(problem -> assertThat(((ModelExecutionException) problem.getCause()).errorCode())
                                .isEqualTo("provider-rejected"));
            } else {
                assertThat(logical.get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("accepted-original");
            }
            assertThat(recovery.find(id)).contains(winner);
        } finally {
            releasePreview.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void storeDeadlinePreventsStaleProviderDispatchDespiteWorkerClockSkew(boolean recoveryCloses) throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var ledger = new PostgresModelAttemptStore(database, tenant, 5);
        var recovery = new PostgresModelAttemptStore(database, tenant, 5);
        var first = new ModelAttemptStore.Identity(run, "call", 1);
        Instant start;
        try (var connection = database.getConnection();
                var statement = connection.createStatement();
                var now = statement.executeQuery("SELECT clock_timestamp()")) {
            now.next();
            start = now.getTimestamp(1).toInstant();
        }
        var workerNow = new AtomicReference<>(start.minusSeconds(2));
        Clock workerClock = new Clock() {
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(java.time.ZoneId zone) { return Clock.fixed(instant(), zone); }
            public Instant instant() { return workerNow.get(); }
        };
        var entries = new java.util.concurrent.CopyOnWriteArrayList<TurnId>();
        var policy = new ModelAttemptPolicy("store-clock-entry", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofSeconds(5), 2, Set.of());
        var accounted = new AccountedAgentModel(model(physical -> {
            entries.add(physical.turnId());
            return CompletableFuture.completedFuture(answer("accepted-second", "0.1"));
        }), ledger, policy, ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), workerClock);
        var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "go")), List.of(), Map.of());
        var context = new ModelCallContext(RunId.of(run), TurnId.of("call"), start.plusSeconds(60), () -> false,
                Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
        var logical = accounted.generate(request, context, event -> {
            if (event instanceof ModelStreamEvent.ProviderEvent provider
                    && "1".equals(provider.attributes().get("attempt"))) {
                Instant deadline = recovery.find(first).orElseThrow().reservation().responseDeadline();
                try (var connection = database.getConnection();
                        var wait = connection.prepareStatement("SELECT clock_timestamp() FROM pg_sleep_until(?)")) {
                    wait.setTimestamp(1, Timestamp.from(deadline));
                    try (var expired = wait.executeQuery()) {
                        expired.next();
                        assertThat(expired.getTimestamp(1).toInstant()).isAfterOrEqualTo(deadline);
                        // Still two seconds behind the actual Store clock. The new
                        // attempt's window has time left, unlike the original.
                        workerNow.set(expired.getTimestamp(1).toInstant().minusSeconds(2));
                    }
                } catch (SQLException unavailable) {
                    throw new AssertionError(unavailable);
                }
                if (recoveryCloses) {
                    assertThat(recovery.closeWindow(first).outcome())
                            .isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
                }
            }
        }).toCompletableFuture();
        assertThat(entries).containsExactly(context.physicalAttempt(2, context.deadline()).turnId());
        assertThat(logical.get(5, TimeUnit.SECONDS).metadata()).containsEntry("accounting.attempt", "2");
        assertThat(recovery.find(first).orElseThrow().outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
        assertThat(recovery.usage(run).decisionCost()).isEqualByComparingTo("0.5");
        assertThat(recovery.usage(run).observedCost()).isEqualByComparingTo("0.1");
        assertThat(recovery.usage(run).billingSettled()).isTrue();
    }

    @Test
    void lateUsageRefinesBillingWithoutReturningUnknownReservationOrReplacingConflictingCharge() throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(database, tenant, 5);
        var r = reserveAndAwaitResponseDeadline(store, run);
        store.closeWindow(r.identity());
        store.recordUsage(r.identity(), "charge", ModelUsage.unreported());
        store.recordUsage(r.identity(), "charge", new ModelUsage(1, 1, new BigDecimal("0.2")));
        store.recordUsage(r.identity(), "charge", new ModelUsage(1, 1, new BigDecimal("0.2")));
        var view = new PostgresModelAttemptStore(database, tenant, 5).usage(run);
        assertThat(view.observedCost()).isEqualByComparingTo("0.2");
        assertThat(view.decisionCost()).isEqualByComparingTo("0.4");
        assertThat(view.billingSettled()).isTrue();
        store.recordUsage(r.identity(), "charge", new ModelUsage(1, 1, new BigDecimal("0.3")));
        assertThat(store.usage(run).conflictingCharges()).isTrue();
        assertThat(store.usage(run).billingSettled()).isFalse();
    }

    @Test
    void rejectedUsageChargeDoesNotChangeThePersistentBillingView() {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(database, tenant, 5);
        var reservation = reservation(run, "call", "0.4", Instant.now().plusSeconds(5));
        store.reserve(reservation);
        var usage = new ModelUsage(1, 1, new BigDecimal("0.001"));
        for (int i = 0; i < 256; i++) {
            store.recordUsage(reservation.identity(), "charge-" + i, usage);
        }
        var full = store.usage(run);
        assertThat(full.billingSettled()).isTrue();
        for (int i = 0; i < 3; i++) {
            String rejected = "overflow-" + i;
            assertThatThrownBy(() -> store.recordUsage(reservation.identity(), rejected, usage))
                .hasMessageContaining("bound exhausted");
            assertThat(new PostgresModelAttemptStore(database, tenant, 5).usage(run)).isEqualTo(full);
        }
        store.recordUsage(reservation.identity(), "charge-0", usage);
        store.recordUsage(reservation.identity(), "charge-0", new ModelUsage(2, 1, new BigDecimal("0.001")));
        assertThat(new PostgresModelAttemptStore(database, tenant, 5).usage(run)).isEqualTo(full);
    }

    @Test
    void committedModelResponseRecoversAcrossMissingCfaReceiptAfterRunDeadline() {
        committedModelResponseRecoversAcrossMissingCfaReceiptAfterRunDeadline(false);
    }

    @Test
    void decoratedGenerationAndAuthorizedEvidenceRecoverWithoutDispatchAndKeepOriginalAcceptanceTime() {
        committedModelResponseRecoversAcrossMissingCfaReceiptAfterRunDeadline(true);
    }

    private void committedModelResponseRecoversAcrossMissingCfaReceiptAfterRunDeadline(boolean decorated) {
        for (String outcome : List.of("response", "bound-violation", "known-failure", "retry-after-deadline",
                "failed-bound-violation")) {
            boolean failedBound = outcome.equals("failed-bound-violation");
            boolean boundViolated = failedBound || outcome.equals("bound-violation");
            boolean reportedFailure = failedBound || outcome.equals("known-failure") || outcome.equals("retry-after-deadline");
            var failureUsage = new ModelUsage(7, 3, new BigDecimal(failedBound ? "0.3" : "0.05"));
            String tenant = UUID.randomUUID().toString();
            var calls = new AtomicInteger();
            var ledger = new PostgresModelAttemptStore(database, tenant, 5);
            var accounted = new AccountedAgentModel(model(context -> {
                        calls.incrementAndGet();
                        if (reportedFailure) {
                            return CompletableFuture.failedFuture(
                                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "BAD_REQUEST",
                                            "known rejection", null, Optional.of("failed-response"),
                                            outcome.equals("retry-after-deadline") ? Optional.of(Duration.ofMinutes(2)) : Optional.empty(),
                                            failureUsage));
                        }
                        return CompletableFuture.completedFuture(
                                answer("saved", outcome.equals("bound-violation") ? "0.3" : "0.1"));
                    }), ledger,
                    new ModelAttemptPolicy("receipt-cut", ModelAttemptPolicy.CostMode.STRICT, true,
                            Duration.ofSeconds(10), 2,
                            failedBound || outcome.equals("retry-after-deadline") ? Set.of("BAD_REQUEST") : Set.of()),
                    ignored -> new ModelAttemptCost(new BigDecimal("0.2"), true), Clock.systemUTC());
            var generationCalls = new AtomicInteger();
            AgentModel entry = decorated ? new AgentModel() {
                public String id() {
                    return accounted.id();
                }

                public ModelCapabilities capabilities() {
                    return accounted.capabilities();
                }

                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    generationCalls.incrementAndGet();
                    return accounted.generate(request, context, sink);
                }
            } : accounted;
            var reads = new AtomicInteger();
            var denied = new AtomicBoolean();
            var acceptedTime = new AtomicReference<Instant>();
            var logicalTurn = new AtomicReference<String>();
            ModelAttemptEvidence reader =
                    new ModelAttemptEvidence() {
                public String modelId() {
                    return accounted.id();
                }

                public ModelAttemptPolicy policy() {
                    return accounted.policy();
                }

                public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
                    reads.incrementAndGet();
                    logicalTurn.set(context.turnId().value());
                    if (denied.get()) {
                        throw new SecurityException("evidence permission revoked");
                    }
                    var accepted = accounted.acceptedOutcome(request, context);
                    accepted.ifPresent(value -> acceptedTime.set(value.observedAt()));
                    return accepted;
                }
            };
            var agent = Agent.builder().id("receipt-cut").version("1").instructions("Answer").model(entry).build();
            var deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.accountedGeneration(new ResolvedModel(ContributionIdentity.of("harnes"
                                            + "s.agent-model:receipt-cut", "1"), entry, Optional.of(reader)),
                            "a".repeat(64), EffectRecoveryPlan.retry(3, Duration.ofMillis(100), Duration.ofSeconds(30)))),
                    List.of(), new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
            var evidence = new PostgresDurableEvidenceStore(database, tenant, 5);
            var cut = new DurableEvidenceStore() {
                public void put(String digest, byte[] bytes) {
                    evidence.put(digest, bytes);
                }

                public byte[] get(String digest) {
                    return evidence.get(digest);
                }

                public Optional<String> receipt(String run, String effect, String operation, String request) {
                    return evidence.receipt(run, effect, operation, request);
                }

                public void confirm(String run, String effect, String operation, String request, String result) {
                    if (operation.equals("provider")) {
                        throw new IllegalStateException("crash after ledger, before receipt");
                    }
                    evidence.confirm(run, effect, operation, request, result);
                }
            };
            Instant started = Instant.now();
            var actions = new DurableAgentProcessActions(digest -> Optional.of(
                            deployment), cut, Clock.systemUTC());
            var initial = actions.initial(DurableAgentProcess.initialFrame(deployment,
                    AgentRequest.text("go").withLimits(RunLimits.builder().maxDuration(Duration.ofMinutes(1)).build()),
                    RunId.of(UUID.randomUUID().toString()), started));
            var provider = actions.materialize(initial, "materialize");
            assertThatThrownBy(() -> actions.provider(provider, "provider")).hasMessageContaining("crash after ledger");
            var recovery = new DurableAgentProcessActions(digest -> Optional.of(
                            deployment), evidence, Clock.fixed(started.plusSeconds(3600), ZoneOffset.UTC));
            if (decorated) {
                denied.set(true);
                assertThatThrownBy(() -> recovery.provider(provider, "provider")).hasMessageContaining(
                        "permission revoked");
                denied.set(false);
                assertThat(generationCalls).hasValue(1);
                assertThat(reads.get()).isGreaterThanOrEqualTo(2);
            }
            var recovered = recovery.provider(provider, "provider");
            assertThat(acceptedTime.get()).isBefore(started.plusSeconds(60));
            assertThat(recovered.route()).isEqualTo("DONE");
            assertThat(recovery.frame(recovered).outcome().termination())
                .isEqualTo(outcome.equals("response") ? RunTermination.COMPLETED : RunTermination.MODEL_FAILURE);
            if (!outcome.equals("response")) {
                assertThat(recovery.frame(recovered).outcome().reasonCode())
                    .isEqualTo(boundViolated ? "MODEL_COST_BOUND_VIOLATED" : "BAD_REQUEST");
            }
            assertThat(recovery.provider(provider, "provider")).isEqualTo(recovered);
            assertThat(calls).hasValue(1);
            var reopened = new PostgresModelAttemptStore(database, tenant, 5);
            assertThat(reopened.usage(provider.runId()).observedCost())
                .isEqualByComparingTo(outcome.equals("response") ? "0.1" : boundViolated ? "0.3" : "0.05");
            if (failedBound) {
                var attempts = reopened.observeCall(provider.runId(), logicalTurn.get());
                assertThat(attempts).hasSize(1);
                var failure = attempts.get(0).attempt().failure().orElseThrow();
                assertThat(failure.retryNotBefore()).isEmpty();
                assertThat(failure.errorCode()).isEqualTo("BAD_REQUEST");
                assertThat(failure.providerResponseId()).contains("failed-response");
                assertThat(failure.usage()).isEqualTo(failureUsage);
                assertThat(failure.observedAt()).isEqualTo(acceptedTime.get());
            }
            if (reportedFailure) {
                var saved = DurableAgentStateCodec.decode(recovery
                            .frame(recovered)
                            .agentState(), RunLimits.builder().maxDuration(Duration.ofMinutes(1)).build());
                assertThat(saved.usage()).isEqualTo(failureUsage);
            }
        }
    }

    @Test
    void workerReplacementWaitsForTheOriginalOpenWindowWithoutRedispatchingItsReservation() throws Exception {
        workerReplacementWaitsForTheOriginalOpenWindowWithoutRedispatchingItsReservation(false);
    }

    @Test
    void emptyDecoratedEvidenceDoesNotMeanAnOpenAttemptCanBeDispatchedAgain() throws Exception {
        workerReplacementWaitsForTheOriginalOpenWindowWithoutRedispatchingItsReservation(true);
    }

    private void workerReplacementWaitsForTheOriginalOpenWindowWithoutRedispatchingItsReservation(boolean decorated)
            throws Exception {
        try (var pool = DurablePostgresFixture.faultConnections(DurablePostgresFixture.fromEnvironment())) {
            workerReplacement(pool, decorated);
        }
    }

    // Count the original 150 ms response window on established connections, independent of login latency.
    private void workerReplacement(DataSource database, boolean decorated) throws Exception {
        String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var ledger = new PostgresModelAttemptStore(database, tenant, 5);
        var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "go")), List.of(), Map.of());
        var policy = policy();
        ledger.reserve(
                new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity(run, "call", 1),
                        ModelRequestIdentity.digest("model", policy.identity(),
                                request), policy, new ModelAttemptCost(new BigDecimal("0.2"), true),
                        new BigDecimal("0.5"), Instant.now().plusSeconds(1)));
        var calls = new AtomicInteger();
        var recovered = new AccountedAgentModel(model(context -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(answer("recovered", "0.1"));
                }), new PostgresModelAttemptStore(database, tenant, 5), policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.2"), true), Clock.systemUTC());
        var context = new ModelCallContext(RunId.of(run), TurnId.of("call"),
                Instant.now().plusSeconds(10), () -> false, Optional.empty(),
                RunLimits.builder().maxCost(new BigDecimal("0.5")).build());
        var logicalCalls = new AtomicInteger();
        AgentModel entry = new AgentModel() {
            public String id() {
                return recovered.id();
            }

            public ModelCapabilities capabilities() {
                return recovered.capabilities();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest exact, ModelCallContext call,
                    Consumer<ModelStreamEvent> sink) {
                logicalCalls.incrementAndGet();
                return recovered.generate(exact, call, sink);
            }
        };
        assertThat(recovered.acceptedOutcome(request, context)).isEmpty();
        var binding = DurableModelBinding.accountedGeneration(new ResolvedModel(ContributionIdentity.of("recovered", "1"),
                        entry, Optional.of(recovered)), "a".repeat(64),
                EffectRecoveryPlan.retry(3, Duration.ofMillis(100), Duration.ofSeconds(30)));
        var pending = (decorated
                ? binding
            .executor()
            .execute(request, context,
                    new DurableEffectContext("provider", context.deadline()))
                : recovered.generate(request, context, ignored -> {}))
            .toCompletableFuture();
        assertThat(calls).hasValue(0);
        var result = pending.get(5, TimeUnit.SECONDS);
        assertThat(result.message().requireTextOnly()).isEqualTo("recovered");
        assertThat(result.usage().costReported()).isFalse();
        assertThat(calls).hasValue(1);
        assertThat(ledger.find(new ModelAttemptStore.Identity(run, "call", 1)).orElseThrow().outcome())
            .isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
        assertThat(ledger.usage(run).decisionCost()).isEqualByComparingTo("0.3");
        assertThat(logicalCalls).hasValue(decorated ? 1 : 0);
    }

    @Test
    void committedFailureDecisionSurvivesWorkerLossWithoutLosingRetryPermissionOrServerDelay() throws Exception {
        for (boolean retryable : new boolean[] {false, true}) {
            String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
            var ledger = new PostgresModelAttemptStore(database, tenant, 5);
            var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "go")), List.of(), Map.of());
            var policy = new ModelAttemptPolicy("failure-cut", ModelAttemptPolicy.CostMode.STRICT, true,
                    Duration.ofSeconds(2), 2, Set.of("RATE_LIMIT"));
            var original = new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity(run, "call", 1),
                    ModelRequestIdentity.digest("model", policy.identity(),
                            request), policy, new ModelAttemptCost(new BigDecimal("0.2"), true), new BigDecimal("0.5"),
                    Instant.now().plusSeconds(2));
            ledger.reserve(original);
            String code = retryable ? "RATE_LIMIT" : "BAD_REQUEST";
            var decision = ledger.fail(original.identity(), Optional.of(code), Duration.ofMillis(400));
            assertThat(decision.failure().orElseThrow().retryNotBefore().isPresent()).isEqualTo(retryable);
            var calls = new AtomicInteger();
            var recovered = new AccountedAgentModel(model(context -> {
                        if (retryable) {
                            assertThat(Instant.now()).isAfterOrEqualTo(decision
                                .failure()
                                .orElseThrow()
                                .retryNotBefore()
                                .orElseThrow());
                        }
                        calls.incrementAndGet();
                        return CompletableFuture.completedFuture(answer("recovered", "0.1"));
                    }), new PostgresModelAttemptStore(database, tenant, 5), policy,
                    ignored -> new ModelAttemptCost(new BigDecimal("0.2"), true), Clock.systemUTC());
            var context = new ModelCallContext(RunId.of(run),
                    TurnId.of("call"), Instant.now().plusSeconds(10),
                    () -> false, Optional.empty(), RunLimits.builder().maxCost(new BigDecimal("0.5")).build());
            var pending = recovered
                .generate(request, context, ignored -> {})
                .toCompletableFuture();
            assertThat(calls).hasValue(0);
            if (retryable) {
                assertThat(pending.get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo(
                        "recovered");
                assertThat(calls).hasValue(1);
                assertThat(ledger.usage(run).decisionCost()).isEqualByComparingTo("0.3");
            } else {
                assertThatThrownBy(pending::join)
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .cause()
                    .isInstanceOfSatisfying(ModelExecutionException.class, failure -> assertThat(failure.errorCode())
                        .isEqualTo(code));
                assertThat(calls).hasValue(0);
                assertThat(ledger.usage(run).decisionCost()).isEqualByComparingTo("0.2");
            }
        }
    }

    @Test
    void lostCommitAcknowledgementDiscardsTheConnectionAndAbortFailureQuarantinesIt() throws Exception {
        for (boolean abortFails : new boolean[] {false, true}) {
            String tenant = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
            var aborts = new AtomicInteger();
            var closes = new AtomicInteger();
            var resets = new AtomicInteger();
            var physical = new AtomicReference<Connection>();
            DataSource faulty = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                                              proxy,
                                                                                                                                                              method,
                                                                                                                                                              args
                                                                                                                                                      ) -> {
                Object value = DurableJdbcFaults.invoke(method, database, args);
                if (!(value instanceof Connection connection)) {
                    return value;
                }
                physical.set(connection);
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (
                                                                                                                                                 p,
                                                                                                                                                 operation,
                                                                                                                                                 arguments
                                                                                                                                         ) -> {
                    if (operation.getName().equals("abort")) {
                        aborts.incrementAndGet();
                        if (abortFails) {
                            throw new SQLException("abort unavailable");
                        }
                    }
                    if (operation.getName().equals("close")) {
                        closes.incrementAndGet();
                    }
                    if (operation.getName().equals("setAutoCommit") && Boolean.TRUE.equals(arguments[0])) {
                        resets.incrementAndGet();
                    }
                    if (abortFails && operation.getName().equals("rollback")) {
                        throw new SQLException("rollback unavailable");
                    }
                    Object returned = DurableJdbcFaults.invoke(operation, connection, arguments);
                    if (operation.getName().equals("commit")) {
                        throw new SQLException("lost committed acknowledgement");
                    }
                    return returned;
                });
            });
            var r = reservation(run, "call", "0.2", Instant.now().plusSeconds(10));
            try {
                assertThatThrownBy(() -> new PostgresModelAttemptStore(faulty, tenant, 5).reserve(r))
                    .hasMessageContaining("storage unavailable");
                assertThat(aborts).hasValue(1);
                assertThat(resets).hasValue(0);
                assertThat(closes).hasValue(abortFails ? 0 : 1);
                var healthy = new PostgresModelAttemptStore(database, tenant, 5);
                assertThat(healthy.reserve(r)).isFalse();
                assertThat(healthy.usage(run).decisionCost()).isEqualByComparingTo("0.2");
            } finally {
                physical.get().close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void nativeDurableRunCompletesWithUnknownCostAndReopenDoesNotRepeatPhysicalAttempts(ProcessRuntimeMode mode)
            throws Exception {
        try (var pool = DurablePostgresFixture.faultConnections(DurablePostgresFixture.fromEnvironment())) {
            nativeRunWithUnknownCost(pool, mode);
        }
    }

    private void nativeRunWithUnknownCost(DataSource database, ProcessRuntimeMode mode) throws Exception {
        String tenant = UUID.randomUUID().toString();
        var store = new PostgresModelAttemptStore(database, tenant, 5);
        var first = new CompletableFuture<ModelResponse>();
        var calls = new AtomicInteger();
        var accounted = new AccountedAgentModel(model(context -> calls.incrementAndGet() == 1
                ? first
                : CompletableFuture.completedFuture(answer("done", "0.1"))), store, policy(),
                ignored -> new ModelAttemptCost(new BigDecimal("0.2"), true), Clock.systemUTC());
        Agent agent =
                Agent
            .builder()
            .id("accounted-durable")
            .version("1")
            .instructions("Answer")
            .model(accounted)
            .build();
        var resolved = new ResolvedModel(ContributionIdentity.of("harness.agent-model:" + agent.id().value(),
                        agent.version()), accounted);
        var binding = DurableModelBinding.accountedGeneration(resolved, "a".repeat(64),
                EffectRecoveryPlan.retry(3, Duration.ofMillis(100), Duration.ofSeconds(30)));
        var deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(binding), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        RunId id;
        AgentResult completion;
        try (var host = DurableAgentFaultFixture.createHost(mode, new PostgresDurableEvidenceStore(database, tenant, 5),
                new PostgresDurableStore(database), deployment)) {
            host.start();
            id = host
                .agents()
                .start(deployment,
                        AgentRequest.text("go").withLimits(RunLimits.builder().maxCost(new BigDecimal("0.5")).build()))
                .id();
            DurableAgentFaultFixture.await(() -> host.agents().result(id) instanceof DurableAgentResult.Completed,
                    "accounted generation completion");
            completion = ((DurableAgentResult.Completed) host.agents().result(id)).result();
            assertThat(completion.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(completion.text()).isEqualTo("done");
            assertThat(completion.usage().costReported()).isFalse();
        }
        assertThat(calls).hasValue(2);
        var frozen = store.usage(id.value()).decisionCost();
        first.complete(answer("late", "0.15"));
        assertThat(new PostgresModelAttemptStore(database, tenant, 5).usage(id.value()).decisionCost())
            .isEqualByComparingTo(frozen);
        try (var host = DurableAgentFaultFixture.createHost(mode, new PostgresDurableEvidenceStore(database, tenant, 5),
                new PostgresDurableStore(database), deployment)) {
            host.start();
            assertThat(((DurableAgentResult.Completed) host.agents().result(id)).result()).isEqualTo(completion);
        }
        assertThat(calls).hasValue(2);
        assertThat(completion.usage().costReported()).isFalse();
    }

    private static ModelAttemptStore.Reservation reserveAndAwaitResponseDeadline(ModelAttemptStore store, String run)
            throws SQLException {
        try (var connection = database.getConnection();
                var clock = connection.createStatement();
                var now = clock.executeQuery("SELECT clock_timestamp()");
                var wait = connection.prepareStatement("SELECT clock_timestamp() FROM pg_sleep_until(?)")) {
            now.next();
            var deadline = now.getTimestamp(1).toInstant().plusSeconds(5);
            var reservation = reservation(run, "call", "0.4", deadline);
            assertThat(store.reserve(reservation)).isTrue();
            wait.setTimestamp(1, Timestamp.from(deadline));
            try (var expired = wait.executeQuery()) {
                expired.next();
                assertThat(expired.getTimestamp(1).toInstant()).isAfterOrEqualTo(deadline);
            }
            return reservation;
        }
    }

    private static boolean reserve(ModelAttemptStore store, ModelAttemptStore.Reservation r) {
        try {
            return store.reserve(r);
        } catch (ModelAttemptBudgetException rejected) {
            return false;
        }
    }

    private static ModelAttemptStore.Reservation reservation(String run, String call, String amount, Instant deadline) {
        return new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity(run, call, 1), "a".repeat(64), policy(),
                new ModelAttemptCost(new BigDecimal(amount), true), BigDecimal.ONE, deadline);
    }

    private static ModelAttemptPolicy policy() {
        return new ModelAttemptPolicy("trusted-generation-test", ModelAttemptPolicy.CostMode.STRICT, true,
                Duration.ofMillis(150), 2, Set.of());
    }

    private static ModelResponse answer(String text, String cost) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(text), text, List.of()), Optional.of(text),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(1, 1, new BigDecimal(cost)), Map.of());
    }

    private static AgentModel model(Function<ModelCallContext, CompletionStage<ModelResponse>> generate) {
        return new AgentModel() {
            public String id() {
                return "model";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return generate.apply(context);
            }
        };
    }
}
