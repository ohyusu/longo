package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.core.model.InMemoryModelAttemptStore;
import io.github.ohyusu.longo.core.model.ModelAttemptBudgetException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.assertj.core.api.Assertions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCallOccurrence;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ProductProviderRetryingModelTest {
    @Test
    void optedInAccountingReservesEveryPhysicalProductRetryAndStopsBeforeOverspend() {
        for (String limit : List.of("0.5", "1.0")) {
            AtomicInteger calls = new AtomicInteger();
            AgentModel delegate = new FixtureModel(ignored -> {
                if (calls.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(
                            new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429",
                                    "rate limited"));
                }
                return CompletableFuture.completedFuture(response());
            });
            var telemetry = new ProductProviderTelemetry();
            var retrying = new ProductProviderRetryingModel(delegate, ProductProviderRetryPolicy.forProvider(
                    ProductHostConfiguration.Provider.DEEPSEEK), telemetry, (delay, task) -> {
                throw new AssertionError("Physical retries must pass accounting");
            });
            var store =
                    new InMemoryModelAttemptStore(Clock.systemUTC());
            var model = new AccountedAgentModel(retrying, store,
                    new ModelAttemptPolicy("product-accounted-test",
                            ModelAttemptPolicy.CostMode.ESTIMATED, true,
                            Duration.ofSeconds(2), 2, Set.of("DEEPSEEK_HTTP_429")),
                    ignored -> new ModelAttemptCost(new BigDecimal(
                                    "0.4"), false), Clock.systemUTC());
            var context = new ModelCallContext(RunId.of("accounted"), TurnId.of("turn"), Instant.now().plusSeconds(10),
                    () -> false, Optional.empty(), RunLimits
                        .builder()
                        .maxCost(new BigDecimal(limit))
                        .build());
            var result = model
                .generate(request(), context, ignored -> {})
                .toCompletableFuture();
            if (limit.equals("0.5")) {
                assertThatThrownBy(result::join)
                    .hasCauseInstanceOf(ModelAttemptBudgetException.class);
                assertThat(calls).hasValue(1);
            } else {
                assertThat(result.join().message().requireTextOnly()).isEqualTo("answer");
                assertThat(calls).hasValue(2);
            }
            assertThat(telemetry.evidenceData()).containsEntry("providerRetryAttempts", 0);
            assertThat(store.find(
                    new ModelAttemptStore.Identity("accounted", "turn", 1)))
                .isPresent();
        }
    }

    @Test
    void realHttpCredentialAndAmbiguousServerFailuresAreNeverReplayed() throws Exception {
        for (int status : new int[] {401, 403, 500}) {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/chat/completions", exchange -> {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
            });
            server.start();
            try (var delegate = new DeepSeekChatCompletionsModel(URI.create(
                            "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key",
                    "deepseek-v4-flash", 512, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10))) {
                ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
                ProductProviderRetryingModel model = new ProductProviderRetryingModel(delegate, ProductProviderRetryPolicy.forProvider(
                        ProductHostConfiguration.Provider.DEEPSEEK), telemetry, (ignored, task) -> task.run());

                CompletionException failure = Assertions.catchThrowableOfType(() -> model
                            .generate(request(), context(), ignored -> {})
                            .toCompletableFuture()
                            .join(), CompletionException.class);

                assertThat(failure).isNotNull();
                assertThat(failure.getCause()).isInstanceOfSatisfying(ModelExecutionException.class, cause -> {
                    assertThat(cause.errorCode()).isEqualTo("DEEPSEEK_HTTP_" + status);
                    assertThat(cause.kind()).isEqualTo(
                            status == 500 ? ModelFailureKind.UNKNOWN : ModelFailureKind.KNOWN_FAILURE);
                });
                assertThat(requests).hasValue(1);
                assertThat(telemetry.evidenceData())
                    .containsEntry("providerRetryAttempts", 0)
                    .containsEntry("providerRetryScheduledAttempts", 0);
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void honorsRealHttpRateLimitWithoutDispatchingInsideTheWindowOrPastDeadline() throws Exception {
        for (int secondsRemaining : new int[] {60, 5}) {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/chat/completions", exchange -> {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Retry-After", "30");
                exchange.sendResponseHeaders(429, -1);
                exchange.close();
            });
            server.start();
            try (var delegate = new DeepSeekChatCompletionsModel(URI.create(
                            "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key",
                    "deepseek-v4-flash", 512, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(60))) {
                AtomicBoolean cancelled = new AtomicBoolean();
                AtomicReference<Duration> wait = new AtomicReference<>();
                AtomicReference<Runnable> retry = new AtomicReference<>();
                CountDownLatch scheduled = new CountDownLatch(1);
                ProductProviderRetryingModel model = new ProductProviderRetryingModel(delegate, ProductProviderRetryPolicy.forProvider(
                        ProductHostConfiguration.Provider.DEEPSEEK), new ProductProviderTelemetry(), (delay, task) -> {
                    wait.set(delay);
                    retry.set(task);
                    scheduled.countDown();
                });
                var future = model
                    .generate(request(), new ModelCallContext(RunId.of("limited"), TurnId.of("turn"),
                            Instant.now().plusSeconds(secondsRemaining), cancelled::get), ignored -> {})
                    .toCompletableFuture();
                if (secondsRemaining == 60) {
                    assertThat(scheduled.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(wait.get()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(future).isNotDone();
                    cancelled.set(true);
                    retry.get().run();
                    assertThatThrownBy(() -> future.get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(AgentCancellationException.class);
                } else {
                    assertThatThrownBy(() -> future.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(
                            ModelExecutionException.class);
                    assertThat(retry.get()).isNull();
                }
                assertThat(requests).hasValue(1);
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void serverWaitIsAMinimumNotRetryPermissionOrACappedBackoff() {
        ProductProviderRetryPolicy policy =
                ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK);
        ModelExecutionException limited =
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited");
        assertThat(policy.delayAfter(limited, 1, Optional.of(Duration.ofSeconds(30)))).contains(Duration.ofSeconds(30));
        assertThat(policy.delayAfter(limited, 1, Optional.of(Duration.ZERO))).contains(Duration.ofMillis(500));
        assertThat(policy.delayAfter(limited, 3, Optional.of(Duration.ofSeconds(30)))).isEmpty();
        assertThat(policy.delayAfter(new ModelExecutionException(ModelFailureKind.UNKNOWN, "DEEPSEEK_HTTP_429",
                        "unknown"), 1, Optional.of(Duration.ofSeconds(30))))
            .isEmpty();
        assertThat(policy.delayAfter(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429",
                        "identified", null, Optional.of("response-1")), 1, Optional.of(Duration.ofSeconds(30))))
            .isEmpty();
        ModelExecutionException adapterHint = new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                "DEEPSEEK_HTTP_429", "rate limited", null, Optional.empty(), Optional.of(Duration.ofSeconds(30)));
        assertThat(policy.delayAfter(adapterHint, 1)).contains(Duration.ofSeconds(30));
    }

    @Test
    void enablesBoundedRateLimitRecoveryForOpenAiAndCompatibleProviders() {
        ModelExecutionException rateLimit =
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "OPENAI_HTTP_429", "rate limited");

        for (ProductHostConfiguration.Provider provider :
                List.of(ProductHostConfiguration.Provider.OPENAI, ProductHostConfiguration.Provider.OPENAI_COMPATIBLE)) {
            ProductProviderRetryPolicy policy = ProductProviderRetryPolicy.forProvider(provider);
            assertThat(policy.maxAttempts()).isEqualTo(3);
            assertThat(policy.delayAfter(rateLimit, 1)).contains(Duration.ofSeconds(5));
            assertThat(policy.delayAfter(rateLimit, 2)).contains(Duration.ofSeconds(10));
            assertThat(policy.delayAfter(rateLimit, 3)).isEmpty();
        }
    }

    @Test
    void retriesOnlyAProvenTransientFailureAndPublishesBothPhases() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel delegate = new FixtureModel((eventSink) -> {
            if (calls.incrementAndGet() == 1) {
                return CompletableFuture.failedFuture(
                        new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
            }
            eventSink.accept(new ModelStreamEvent.OutputTextDelta("answer"));
            return CompletableFuture.completedFuture(response());
        });
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        ProductProviderRetryPolicy policy = new ProductProviderRetryPolicy(3, Duration.ofMillis(500),
                Duration.ofSeconds(2), Set.of("DEEPSEEK_HTTP_429"));
        ProductProviderRetryingModel retrying =
                new ProductProviderRetryingModel(delegate, policy, telemetry, (ignored, task) -> task.run());
        AtomicInteger clock = new AtomicInteger();
        long[] nanos = {0, 5_000_000, 20_000_000};
        ProductProviderTelemetryModel observed = new ProductProviderTelemetryModel(retrying, ProductProviderUsageNormalizer.totalsOnly(), telemetry, () -> nanos[clock.getAndIncrement()]);
        List<ModelStreamEvent> events = new ArrayList<>();
        ModelCallContext callContext = context();

        ModelResponse result = observed.generate(request(), callContext, events::add).toCompletableFuture().join();

        assertThat(result.message().requireTextOnly()).isEqualTo("answer");
        assertThat(calls).hasValue(2);
        assertThat(events).hasSize(4);
        assertThat(events.get(0)).isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> {
            assertThat(event.code()).isEqualTo(ProductProviderRetryingModel.EVENT_CODE);
            assertThat(event.attributes())
                .containsEntry("phase", "BACKOFF")
                .containsEntry("failedAttempt", "1")
                .containsEntry("nextAttempt", "2")
                .containsEntry("maxAttempts", "3")
                .containsEntry("delayMillis", "500")
                .containsEntry("failureCode", "DEEPSEEK_HTTP_429");
        });
        assertThat(events.get(1))
            .isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> assertThat(event.attributes())
                .containsEntry("phase", "ATTEMPT"));
        assertThat(events.get(2)).isInstanceOf(ModelStreamEvent.OutputTextDelta.class);
        assertThat(events.get(3)).isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> {
            assertThat(event.code()).isEqualTo(ProductProviderTelemetryModel.EVENT_CODE);
            assertThat(event.attributes()).containsEntry("firstEventMillis", "5").containsEntry("completionMillis", "20");
        });
        assertThat(telemetry.evidenceData())
            .containsEntry("providerRetryAttempts", 1)
            .containsEntry("providerRetryBackoffMillis", "500")
            .containsEntry("providerRetryFailureCodes", List.of("DEEPSEEK_HTTP_429"));
        assertThat(callContext.occurrence().snapshot())
            .isEqualTo(new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 2));
    }

    @Test
    void neverRetriesUnknownOutcomesOrFailuresWithProviderIdentity() {
        assertNotRetried(
                new ModelExecutionException(ModelFailureKind.UNKNOWN, "DEEPSEEK_STREAM_IDLE_TIMEOUT", "outcome unknown"));
        assertNotRetried(
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429",
                        "provider identified response", null, Optional.of("response-1")));
    }

    @Test
    void neverRetriesDeterministicProviderRejections() {
        assertNotRetried(
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_422", "invalid request"));
    }

    @Test
    void exhaustsTheExactAttemptBudgetWithoutAnUnboundedLoop() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel delegate = new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
        });
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        ProductProviderRetryingModel model = new ProductProviderRetryingModel(delegate, new ProductProviderRetryPolicy(3,
                Duration.ofMillis(500), Duration.ofSeconds(2), Set.of("DEEPSEEK_HTTP_429")), telemetry, (ignored, task) -> task.run());

        assertThatThrownBy(() -> model
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(ModelExecutionException.class);
        assertThat(calls).hasValue(3);
        assertThat(telemetry.evidenceData())
            .containsEntry("providerRetryAttempts", 2)
            .containsEntry("providerRetryBackoffMillis", "1500");
    }

    @Test
    void cancellationDuringBackoffPreventsTheNextDispatch() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<Runnable> pending = new AtomicReference<>();
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AgentModel delegate = new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_CONNECT_FAILED",
                            "connection unavailable"));
        });
        ProductProviderRetryingModel model = new ProductProviderRetryingModel(delegate, new ProductProviderRetryPolicy(3,
                Duration.ofMillis(500), Duration.ofSeconds(2), Set.of("DEEPSEEK_CONNECT_FAILED")), telemetry, (ignored,
                                                                                                                      task
                                                                                                              ) -> pending.set(
                task));
        ModelCallContext context =
                new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10), cancelled::get);

        CompletableFuture<ModelResponse> result =
                model
            .generate(request(), context, ignored -> {})
            .toCompletableFuture();
        assertThat(pending.get()).isNotNull();
        assertThat(result.isDone()).isFalse();
        assertThat(telemetry.evidenceData())
            .containsEntry("providerRetryAttempts", 0)
            .containsEntry("providerRetryScheduledAttempts", 1);
        cancelled.set(true);
        assertThat(context.cancellationToken().isCancellationRequested()).isTrue();
        pending.get().run();

        assertThat(result.isCompletedExceptionally()).isTrue();
        assertThatThrownBy(result::join)
            .hasCauseInstanceOf(AgentCancellationException.class);
        assertThat(calls).hasValue(1);
        assertThat(telemetry.evidenceData()).containsEntry("providerRetryAttempts", 0);
        assertThat(context.occurrence().snapshot().phase()).isEqualTo(ModelCallOccurrence.Phase.SETTLED_KNOWN);
    }

    @Test
    void overdueRetryCallbackDoesNotPublishAnAttemptThatNeverStarted() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-09-10T10:00:00Z"));
        Clock clock = new Clock() {
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            public Clock withZone(ZoneId zone) {
                return this;
            }

            public Instant instant() {
                return now.get();
            }
        };
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Runnable> pending = new AtomicReference<>();
        List<ModelStreamEvent> events = new ArrayList<>();
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AgentModel delegate = new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
        });
        var model = new ProductProviderRetryingModel(delegate,
                new ProductProviderRetryPolicy(3, Duration.ofMillis(500), Duration.ofSeconds(2),
                        Set.of("DEEPSEEK_HTTP_429")), telemetry, (delay, task) -> pending.set(task), clock);
        var context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), now.get().plusSeconds(10), () -> false);
        var result = model.generate(request(), context, events::add).toCompletableFuture();
        now.set(now.get().plusSeconds(11));
        pending.get().run();
        assertThat(result.isCompletedExceptionally()).isTrue();
        assertThat(calls).hasValue(1);
        assertThat(events)
            .filteredOn(event -> event instanceof ModelStreamEvent.ProviderEvent provider
                    && "ATTEMPT".equals(provider.attributes().get("phase")))
            .isEmpty();
        assertThat(telemetry.evidenceData())
            .containsEntry("providerRetryAttempts", 0)
            .containsEntry("providerRetryScheduledAttempts", 1);
    }

    @Test
    void runtimeCancellationDuringBackoffIsCancelledWithoutFalseUnknown() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch backoffScheduled = new CountDownLatch(1);
        AgentModel delegate = new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_CONNECT_FAILED",
                            "connection unavailable"));
        });
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AgentModel retrying = new ProductProviderRetryingModel(delegate, new ProductProviderRetryPolicy(3,
                Duration.ofSeconds(1), Duration.ofSeconds(2), Set.of("DEEPSEEK_CONNECT_FAILED")), telemetry, (ignored,
                                                                                                                     task
                                                                                                             ) -> backoffScheduled.countDown());
        AgentModel observed =
                new ProductProviderTelemetryModel(retrying, ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        Agent agent = Agent.builder().id("retry-cancel").instructions("Reply once").model(observed).build();

        try (AgentRunner runner = AgentRunners.create()) {
            AgentRunHandle handle = runner.start(agent, AgentRequest.text("cancel during backoff"));
            assertThat(backoffScheduled.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(handle
                .cancel("user cancelled retry")
                .toCompletableFuture()
                .get(1, TimeUnit.SECONDS)
                .accepted()).isTrue();

            AgentResult result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);

            assertThat(result.termination()).isEqualTo(RunTermination.CANCELLED);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("run.cancelled");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void runtimeDeadlineDuringBackoffIsKnownLimitRatherThanUnknown() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch backoffScheduled = new CountDownLatch(1);
        AgentModel delegate = new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_CONNECT_FAILED",
                            "connection unavailable"));
        });
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AgentModel retrying = new ProductProviderRetryingModel(delegate, new ProductProviderRetryPolicy(3,
                Duration.ofMillis(10), Duration.ofMillis(20), Set.of("DEEPSEEK_CONNECT_FAILED")), telemetry, (ignored,
                                                                                                                     task
                                                                                                             ) -> backoffScheduled.countDown());
        AgentModel observed =
                new ProductProviderTelemetryModel(retrying, ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        Agent agent = Agent.builder().id("retry-deadline").instructions("Reply once").model(observed).build();
        AgentRequest request = AgentRequest
            .text("wait in backoff")
            .withLimits(RunLimits.builder().maxDuration(Duration.ofMillis(250)).build());

        try (AgentRunner runner = AgentRunners.create()) {
            AgentRunHandle handle = runner.start(agent, request);
            assertThat(backoffScheduled.await(1, TimeUnit.SECONDS)).isTrue();

            AgentResult result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);

            assertThat(result.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("budget.duration");
            assertThat(calls).hasValue(1);
        }
    }

    private static void assertNotRetried(ModelExecutionException failure) {
        AtomicInteger calls = new AtomicInteger();
        AgentModel delegate = new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(failure);
        });
        ProductProviderRetryingModel model = new ProductProviderRetryingModel(delegate, new ProductProviderRetryPolicy(3,
                Duration.ofMillis(500), Duration.ofSeconds(2), Set.of("DEEPSEEK_HTTP_429")), new ProductProviderTelemetry(), (
                                                                                                                                     ignored,
                                                                                                                                     task
                                                                                                                             ) -> task.run());

        assertThatThrownBy(() -> model
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCause(failure);
        assertThat(calls).hasValue(1);
    }

    @Test
    void cancellationCrossesBothProductDecoratorsToTheActiveProvider() {
        CompletableFuture<ModelResponse> provider = new CompletableFuture<>();
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AgentModel retrying = new ProductProviderRetryingModel(new FixtureModel(ignored -> provider),
                ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK), telemetry);
        AgentModel observed =
                new ProductProviderTelemetryModel(retrying, ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        ModelCallContext context = context();

        CompletableFuture<ModelResponse> result =
                observed
            .generate(request(), context, ignored -> {})
            .toCompletableFuture();
        assertThat(result.cancel(true)).isTrue();

        assertThat(provider.isCancelled()).isTrue();
        assertThat(context.occurrence().snapshot().provesNoActiveAttempt()).isFalse();
        assertThat(telemetry.evidenceData()).containsEntry("providerRetryAttempts", 0);
    }

    @Test
    void cancellingTheRetryCancelsOnlyItsCurrentAttemptAndPreservesTheInterruptFlag() {
        for (boolean interrupt : new boolean[] {false, true}) {
            AtomicReference<Boolean> forwarded = new AtomicReference<>();
            CompletableFuture<ModelResponse> provider = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    forwarded.set(mayInterruptIfRunning);
                    return super.cancel(mayInterruptIfRunning);
                }
            };
            CompletableFuture<ModelResponse> first = CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
            AtomicInteger calls = new AtomicInteger();
            AtomicReference<Runnable> retry = new AtomicReference<>();
            ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
            var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> calls.incrementAndGet() == 1
                    ? first
                    : provider), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK), telemetry, (
                                                                                                                                        delay,
                                                                                                                                        task
                                                                                                                                ) -> retry.set(
                    task));
            var result = model
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture();
            retry.get().run();

            assertThat(result.cancel(interrupt)).isTrue();
            assertThat(provider.isCancelled()).isTrue();
            assertThat(forwarded.get()).isEqualTo(interrupt);
            assertThat(first.isCancelled()).isFalse();
            assertThat(calls).hasValue(2);
            assertThat(telemetry.evidenceData()).containsEntry("providerRetryAttempts", 1);
        }
    }

    @Test
    void cancellationBeforeARetryReturnsItsStageCancelsTheLateStage() throws Exception {
        AtomicReference<Runnable> retry = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<ModelResponse> provider = new CompletableFuture<>();
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
            if (calls.incrementAndGet() == 1) {
                return CompletableFuture.failedFuture(
                        new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
            }
            entered.countDown();
            try {
                if (!release.await(3, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test release timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return provider;
        }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK), new ProductProviderTelemetry(), (
                                                                                                                                        delay,
                                                                                                                                        task
                                                                                                                                ) -> retry.set(
                task));
        var result = model
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var dispatch = executor.submit(retry.get());
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(result.cancel(true)).isTrue();
            } finally {
                release.countDown();
            }
            dispatch.get(2, TimeUnit.SECONDS);
            assertThat(provider.isCancelled()).isTrue();
            assertThat(calls).hasValue(2);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void cancellingOneLogicalCallDoesNotCancelAnotherOnTheSameModel() {
        CompletableFuture<ModelResponse> first = new CompletableFuture<>();
        CompletableFuture<ModelResponse> second = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> calls.incrementAndGet() == 1
                ? first
                : second), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK),
                new ProductProviderTelemetry());
        var a = model
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture();
        var b = model
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture();

        assertThat(a.cancel(true)).isTrue();
        assertThat(first.isCancelled()).isTrue();
        assertThat(second).isNotDone();
        second.complete(response());
        assertThat(b.join()).isEqualTo(response());
        assertThat(b.cancel(true)).isFalse();
    }

    @Test
    void futureCancellationDuringBackoffDoesNotRequireACooperativeTokenToPreventDispatch() {
        AtomicReference<Runnable> retry = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
        }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK), new ProductProviderTelemetry(), (
                                                                                                                                        delay,
                                                                                                                                        task
                                                                                                                                ) -> retry.set(
                task));
        ModelCallContext context = context();
        var result = model
            .generate(request(), context, ignored -> {})
            .toCompletableFuture();
        assertThat(result.cancel(true)).isTrue();
        assertThat(context.occurrence().snapshot()).isEqualTo(
                new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 1));
        retry.get().run();
        assertThat(calls).hasValue(1);
        assertThat(context.occurrence().snapshot().provesNoActiveAttempt()).isTrue();
    }

    @Test
    void cancelledBackoffReleasesTheRequestEvenWhileTheSchedulerRetainsItsTask() throws Exception {
        var retained = new AtomicReference<Runnable>();
        var collected = new ReferenceQueue<ModelRequest>();
        var reference = cancelLongBackoff(retained, collected);
        assertThat(retained.get()).isNotNull();
        for (int attempt = 0; attempt < 40 && !reference.refersTo(null); attempt++) {
            System.gc();
            collected.remove(25);
        }
        assertThat(reference.refersTo(null))
                .as("a cancelled Run must not retain its original request until the backoff expires").isTrue();
        retained.get().run();
    }

    private static WeakReference<ModelRequest> cancelLongBackoff(AtomicReference<Runnable> retained,
            ReferenceQueue<ModelRequest> collected) {
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> CompletableFuture.failedFuture(
                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited",
                        null, Optional.empty(), Optional.of(Duration.ofHours(1))))),
                ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK),
                new ProductProviderTelemetry(), (delay, task) -> {
                    assertThat(delay).isEqualTo(Duration.ofHours(1));
                    retained.set(task);
                });
        var original = request();
        var context = new ModelCallContext(RunId.of("retention"), TurnId.of("turn"),
                Instant.now().plus(Duration.ofHours(2)), () -> false);
        var result = model.generate(original, context, ignored -> {}).toCompletableFuture();
        assertThat(result).isNotDone();
        assertThat(result.cancel(true)).isTrue();
        return new WeakReference<>(original, collected);
    }

    @Test
    void cancellationDuringBackoffObservationDoesNotPublishARetainedRetry() throws Exception {
        var upstream = new CompletableFuture<ModelResponse>();
        var calls = new AtomicInteger();
        var scheduled = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
                calls.incrementAndGet();
                return upstream;
            }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK),
                    new ProductProviderTelemetry(), (delay, task) -> scheduled.incrementAndGet());
            var context = context();
            var result = model.generate(request(), context, event -> {
                if (event instanceof ModelStreamEvent.ProviderEvent provider
                        && "BACKOFF".equals(provider.attributes().get("phase"))) {
                    entered.countDown();
                    try {
                        assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }
            }).toCompletableFuture();
            var failing = worker.submit(() -> upstream.completeExceptionally(new ModelExecutionException(
                    ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited")));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(result.cancel(true)).isTrue();
            assertThat(context.occurrence().snapshot()).isEqualTo(
                    new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 1));
            release.countDown();
            assertThat(failing.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(calls).hasValue(1);
            assertThat(scheduled).hasValue(0);
        } finally {
            release.countDown();
            worker.shutdownNow();
            assertThat(worker.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aScheduledRetryOwnsOnlyOneDispatchEvenIfItsCallbackIsDeliveredTwice() {
        var calls = new AtomicInteger();
        var retry = new AtomicReference<Runnable>();
        var second = new CompletableFuture<ModelResponse>();
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
            if (calls.incrementAndGet() == 1) return CompletableFuture.failedFuture(new ModelExecutionException(
                    ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
            return second;
        }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK),
                new ProductProviderTelemetry(), (delay, task) -> retry.set(task));
        var context = context();
        var result = model.generate(request(), context, ignored -> {}).toCompletableFuture();
        retry.get().run();
        retry.get().run();
        assertThat(calls).hasValue(2);
        assertThat(result).isNotDone();
        second.complete(response());
        assertThat(result.join()).isEqualTo(response());
        assertThat(context.occurrence().snapshot()).isEqualTo(
                new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 2));
    }

    @Test
    void runtimeStopReachesTheProviderButDoesNotClaimAKnownRemoteOutcome() throws Exception {
        CompletableFuture<ModelResponse> provider = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        provider.whenComplete((value, failure) -> {
            if (provider.isCancelled()) {
                cancelled.countDown();
            }
        });
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AgentModel retrying = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
                    entered.countDown();
                    return provider;
                }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK), telemetry);
        AgentModel observed =
                new ProductProviderTelemetryModel(retrying, ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        Agent agent = Agent
            .builder()
            .id("cancel-active-provider")
            .instructions("Reply once")
            .model(observed)
            .build();
        try (AgentRunner runner = AgentRunners.create()) {
            AgentRunHandle handle = runner.start(agent, AgentRequest.text("work"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            handle.cancel("stop").toCompletableFuture().get(2, TimeUnit.SECONDS);
            AgentResult result = handle.result().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.termination()).isEqualTo(RunTermination.MODEL_OUTCOME_UNKNOWN);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("model.cancelled-outcome-unknown");
        }
    }

    @Test
    void backoffObserverErrorSettlesTheKnownAttemptWithoutRetrying() {
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Runnable> pending = new AtomicReference<>();
        AssertionError observerFailure = new AssertionError("backoff observer failed");
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return upstream;
        }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK),
                new ProductProviderTelemetry(), (delay, task) -> pending.set(task));
        ModelCallContext context = context();
        var result = model.generate(request(), context, ignored -> { throw observerFailure; }).toCompletableFuture();

        upstream.completeExceptionally(new ModelExecutionException(
                ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));

        assertThat(result).isDone();
        assertThatThrownBy(result::join).hasCause(observerFailure);
        assertThat(calls).hasValue(1);
        assertThat(pending.get()).isNull();
        assertThat(context.occurrence().snapshot())
                .isEqualTo(new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 1));
    }

    @Test
    void attemptObserverErrorCompletesThePendingRetryWithoutDispatch() {
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Runnable> pending = new AtomicReference<>();
        AssertionError observerFailure = new AssertionError("attempt observer failed");
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
            calls.incrementAndGet();
            return upstream;
        }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK),
                new ProductProviderTelemetry(), (delay, task) -> pending.set(task));
        ModelCallContext context = context();
        var result = model.generate(request(), context, event -> {
            if (event instanceof ModelStreamEvent.ProviderEvent provider
                    && "ATTEMPT".equals(provider.attributes().get("phase"))) {
                throw observerFailure;
            }
        }).toCompletableFuture();
        upstream.completeExceptionally(new ModelExecutionException(
                ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
        assertThat(pending.get()).isNotNull();

        assertThatThrownBy(() -> pending.get().run()).isSameAs(observerFailure);

        assertThat(result).isDone();
        assertThatThrownBy(result::join).hasCause(observerFailure);
        assertThat(calls).hasValue(1);
        assertThat(context.occurrence().snapshot())
                .isEqualTo(new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 1));
    }

    @Test
    void runtimeObserverFailureRemainsObservationalAcrossBothRetryPhases() {
        AtomicInteger calls = new AtomicInteger();
        var model = new ProductProviderRetryingModel(new FixtureModel(ignored -> {
            if (calls.incrementAndGet() == 1) {
                return CompletableFuture.failedFuture(new ModelExecutionException(
                        ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
            }
            return CompletableFuture.completedFuture(response());
        }), ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK),
                new ProductProviderTelemetry(), (delay, task) -> task.run());
        ModelCallContext context = context();

        var result = model.generate(request(), context, ignored -> {
            throw new IllegalStateException("optional observer failed");
        }).toCompletableFuture();

        assertThat(result).isDone();
        assertThat(result.join()).isEqualTo(response());
        assertThat(calls).hasValue(2);
        assertThat(context.occurrence().snapshot())
                .isEqualTo(new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 2));
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "fixture")), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10), () -> false);
    }

    private static ModelResponse response() {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("assistant"), "answer", List.of()),
                Optional.of("provider-response"), ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(10, 2),
                Map.of());
    }

    private record FixtureModel(Attempt attempt) implements AgentModel {
        @Override
        public String id() {
            return "fixture";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            return attempt.generate(eventSink);
        }
    }

    @FunctionalInterface
    private interface Attempt {
        CompletionStage<ModelResponse> generate(Consumer<ModelStreamEvent> eventSink);
    }
}
