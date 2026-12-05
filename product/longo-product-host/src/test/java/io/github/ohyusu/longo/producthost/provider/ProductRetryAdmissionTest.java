package io.github.ohyusu.longo.producthost.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ProductRetryAdmissionTest {
    @Test
    void successfulFutureCancellationDuringAttemptObservationPreventsDispatch() throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch observing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var result = fixture.generate(event -> {
            if (isAttempt(event)) {
                observing.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("attempt observation was not released");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var callback = executor.submit(fixture.pending.get());
            assertThat(observing.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(result.cancel(true)).isTrue();
            assertThat(fixture.cancelled).isFalse();
            release.countDown();
            callback.get(3, TimeUnit.SECONDS);
            fixture.assertNoRetryDispatch();
            assertThat(result).isCancelled();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void cooperativeCancellationDuringAttemptObservationPreventsDispatch() {
        Fixture fixture = new Fixture();
        var result = fixture.generate(event -> {
            if (isAttempt(event)) {
                fixture.cancelled.set(true);
            }
        });
        fixture.pending.get().run();
        fixture.assertNoRetryDispatch();
        assertThatThrownBy(result::join).hasCauseInstanceOf(AgentCancellationException.class);
    }

    @Test
    void deadlineExpiringDuringAttemptObservationPreventsDispatch() {
        Fixture fixture = new Fixture();
        var result = fixture.generate(event -> {
            if (isAttempt(event)) {
                fixture.now.set(fixture.context.deadline());
            }
        });
        fixture.pending.get().run();
        fixture.assertNoRetryDispatch();
        assertThatThrownBy(result::join).hasCauseInstanceOf(AgentCancellationException.class);
    }

    @Test
    void timelyRetryStillSettlesItsSecondPhysicalAttempt() {
        Fixture fixture = new Fixture();
        var result = fixture.generate(ignored -> {});
        fixture.pending.get().run();
        assertThat(result.join().message().requireTextOnly()).isEqualTo("answer");
        assertThat(fixture.calls).hasValue(2);
        assertThat(fixture.context.occurrence().snapshot())
            .isEqualTo(new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 2));
        assertThat(fixture.telemetry.evidenceData()).containsEntry("providerRetryAttempts", 1);
    }

    private static boolean isAttempt(ModelStreamEvent event) {
        return event instanceof ModelStreamEvent.ProviderEvent provider
                && ProductProviderRetryingModel.EVENT_CODE.equals(provider.code())
                && "ATTEMPT".equals(provider.attributes().get("phase"));
    }

    private static final class Fixture {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicReference<Runnable> pending = new AtomicReference<>();
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-18T10:00:00Z"));
        final ModelCallContext context = new ModelCallContext(RunId.of("retry-admission"), TurnId.of("turn"),
                now.get().plusSeconds(30), cancelled::get);
        final ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        final ProductProviderRetryingModel model = new ProductProviderRetryingModel(new AgentModel() {
            @Override
            public String id() {
                return "retry-admission";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                if (calls.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(new ModelExecutionException(
                            ModelFailureKind.KNOWN_FAILURE, "DEEPSEEK_HTTP_429", "rate limited"));
                }
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(MessageId.of("assistant"), "answer", List.of()),
                        Optional.of("provider-response"), ModelResponseStatus.COMPLETE, "stop",
                        ModelUsage.tokens(10, 2), Map.of()));
            }
        }, ProductProviderRetryPolicy.forProvider(ProductHostConfiguration.Provider.DEEPSEEK), telemetry,
                (delay, task) -> pending.set(task), new Clock() {
                    @Override
                    public ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    @Override
                    public Clock withZone(ZoneId zone) {
                        return this;
                    }

                    @Override
                    public Instant instant() {
                        return now.get();
                    }
                });

        CompletableFuture<ModelResponse> generate(Consumer<ModelStreamEvent> events) {
            return model.generate(new ModelRequest(
                    List.of(AgentMessage.user(MessageId.of("user"), "retry admission")),
                    List.of(), Map.of()), context, events).toCompletableFuture();
        }

        void assertNoRetryDispatch() {
            assertThat(calls).hasValue(1);
            assertThat(context.occurrence().snapshot())
                .isEqualTo(new ModelCallOccurrence.Snapshot(ModelCallOccurrence.Phase.SETTLED_KNOWN, 1));
            assertThat(telemetry.evidenceData()).containsEntry("providerRetryAttempts", 0);
        }
    }
}
