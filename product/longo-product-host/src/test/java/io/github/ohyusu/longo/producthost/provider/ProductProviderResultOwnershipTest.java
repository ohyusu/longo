package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ProductProviderResultOwnershipTest {
    @Test
    void retryCancellationReleasesTheDelegateBeforeConsumerCallbacks() throws Exception {
        assertCleanupBeforeCallback(false);
    }

    @Test
    void telemetryCancellationReleasesTheDelegateBeforeConsumerCallbacks() throws Exception {
        assertCleanupBeforeCallback(true);
    }

    @Test
    void aSynchronousSourceFailureCannotReplaceAnAcceptedConsumerCancellation() {
        for (boolean telemetry : new boolean[] {false, true}) {
            AtomicReference<Boolean> forwarded = new AtomicReference<>();
            var failure = new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "FIXTURE_STOP", "stopped");
            CompletableFuture<ModelResponse> source = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean interrupt) {
                    forwarded.set(interrupt);
                    completeExceptionally(failure);
                    return false;
                }
            };
            var result = wrap(new FixtureModel(() -> source), telemetry)
                    .generate(request(), context(), ignored -> {}).toCompletableFuture();

            assertTrue(result.cancel(false));
            assertTrue(result.isCancelled());
            assertEquals(Boolean.FALSE, forwarded.get());
            assertSame(failure, source.handle((value, error) -> error).join());
        }
    }

    @Test
    void aTelemetryAggregationFailureCannotStrandAKnownProviderResponse() throws Exception {
        var first = response(Long.MAX_VALUE);
        var second = response(1);
        AtomicInteger calls = new AtomicInteger();
        var ledger = new ProductProviderTelemetry();
        var model = new ProductProviderTelemetryModel(
                new FixtureModel(() -> CompletableFuture.completedFuture(calls.getAndIncrement() == 0 ? first : second)),
                ProductProviderUsageNormalizer.totalsOnly(), ledger);

        assertSame(first, model.generate(request(), context(), ignored -> {}).toCompletableFuture().get(2, TimeUnit.SECONDS));
        var result = model.generate(request(), context(), ignored -> {}).toCompletableFuture();
        assertSame(second, result.get(2, TimeUnit.SECONDS));
        assertEquals(2, calls.get());
        var evidence = ledger.snapshot();
        assertEquals(Long.MAX_VALUE, evidence.usage().inputTokens());
        assertFalse(evidence.usage().inputTokensReported(), "An unrepresentable aggregate must remain unknown");
        assertEquals(1, evidence.latestCallUsage().inputTokens());
        assertTrue(evidence.latestCallUsage().inputTokensReported());
        assertEquals(2, evidence.settledCalls());
    }

    private static void assertCleanupBeforeCallback(boolean telemetry) throws Exception {
        for (boolean interrupt : new boolean[] {false, true}) {
            AtomicReference<Boolean> forwarded = new AtomicReference<>();
            CompletableFuture<ModelResponse> source = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean requestedInterrupt) {
                    forwarded.set(requestedInterrupt);
                    return super.cancel(requestedInterrupt);
                }
            };
            var result = wrap(new FixtureModel(() -> source), telemetry)
                    .generate(request(), context(), ignored -> {}).toCompletableFuture();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
            result.whenComplete((response, failure) -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Consumer callback was not released");
                    }
                } catch (Throwable callbackProblem) {
                    callbackFailure.set(callbackProblem);
                    if (callbackProblem instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            FutureTask<Boolean> cancellation = new FutureTask<>(() -> result.cancel(interrupt));
            Thread worker = new Thread(cancellation, "product-provider-cancellation");
            worker.start();
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS), "Consumer callback was not reached");
                assertTrue(source.isCancelled(), "The active provider must already be cancelled while the consumer waits");
                assertEquals(interrupt, forwarded.get());
            } finally {
                release.countDown();
                worker.join(2_000);
                if (worker.isAlive()) {
                    worker.interrupt();
                    worker.join(2_000);
                }
                assertFalse(worker.isAlive(), "Cancellation worker did not terminate");
            }
            assertTrue(cancellation.get(2, TimeUnit.SECONDS));
            assertNull(callbackFailure.get());
        }
    }

    private static AgentModel wrap(AgentModel delegate, boolean telemetry) {
        var ledger = new ProductProviderTelemetry();
        return telemetry
                ? new ProductProviderTelemetryModel(delegate, ProductProviderUsageNormalizer.totalsOnly(), ledger)
                : new ProductProviderRetryingModel(delegate,
                        new ProductProviderRetryPolicy(1, Duration.ofMillis(1), Duration.ofMillis(1), Set.of()), ledger);
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "fixture")), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30), () -> false);
    }

    private static ModelResponse response(long inputTokens) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("answer"), "done", List.of()),
                Optional.of("provider-response"), ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(inputTokens, 0),
                Map.of());
    }

    private record FixtureModel(Supplier<CompletionStage<ModelResponse>> source) implements AgentModel {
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
            return source.get();
        }
    }
}
