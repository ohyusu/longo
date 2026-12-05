package io.github.ohyusu.longo.opentelemetry;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunners;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * Uses the real Runner and real OTel SDK. A start-only span
 * processor supplies the deterministic boundary; no sleep or synthetic event
 * stream is used. Cancelling a caller's wait must not stop the observation.
 */
class OpenTelemetryResultOwnershipTest {
    private static final String RUN_SPAN = "longo.run";
    private static final String MODEL_SPAN = "longo.model";
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("longo.outcome");

    @ParameterizedTest
    @EnumSource(CallerMutation.class)
    void aCallerCannotSettleTheObservationOrStrandItsSpans(CallerMutation mutation) throws Exception {
        CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        CountDownLatch providerEntered = new CountDownLatch(1);
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "otel-owned-completion";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                providerEntered.countDown();
                return response;
            }
        };
        Agent agent = Agent.builder().id("otel-owned-completion").instructions("Answer").model(model).build();
        StartedSpans started = new StartedSpans();
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider traces = SdkTracerProvider
            .builder()
            .addSpanProcessor(started)
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build();
        try (OpenTelemetrySdk telemetry = OpenTelemetrySdk.builder().setTracerProvider(traces).build();
                var runner = AgentRunners.create()) {
            var handle = runner.start(agent, AgentRequest.text("go"));
            CompletionStage<Void> observed = new OpenTelemetryAgentObserver(telemetry).observe(handle, Context.root());
            // A dependent observation remains an ordinary wait. It does not
            // acquire completion authority even when another caller mutates its
            // own toCompletableFuture() value.
            CompletableFuture<Boolean> observationSucceeded =
                    observed
                .handle((ignored, failure) -> failure == null)
                .toCompletableFuture();
            CompletableFuture<Void> callerWait = observed.toCompletableFuture();
            assertThat(providerEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(started.bothStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(started.spans.keySet()).containsExactlyInAnyOrder(RUN_SPAN, MODEL_SPAN);
            assertThat(exporter.getFinishedSpanItems()).isEmpty();

            mutation.apply(callerWait);
            response.complete(answer());
            assertThat(handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS).termination())
                .isEqualTo(RunTermination.COMPLETED);
            boolean observedNormally = observationSucceeded.get(5, TimeUnit.SECONDS);
            List<SpanData> spans = exporter.getFinishedSpanItems();
            // On the old implementation all four variants leave the started
            // spans unended. CANCEL/TIMEOUT/FAIL also poison the independent wait.
            // On the fix, awaiting the untouched observation guarantees that the
            // real terminal event and publisher end have been consumed first.
            assertSoftly(softly -> {
                softly.assertThat(observedNormally).as("real observation completed normally").isTrue();
                softly.assertThat(spans).extracting(SpanData::getName).containsExactlyInAnyOrder(RUN_SPAN, MODEL_SPAN);
                softly
                    .assertThat(started.spans.values())
                    .allMatch(span -> !span.isRecording());
                for (SpanData span : spans) {
                    softly
                        .assertThat(span.getAttributes().get(OUTCOME))
                        .isEqualTo(span.getName().equals(RUN_SPAN) ? "completed" : "observed");
                }
            });
        } finally {
            // Release the real provider even if a fixture assertion fails.
            response.complete(answer());
        }
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "done", List.of()));
    }

    enum CallerMutation {
        CANCEL,
        TIMEOUT,
        COMPLETE,
        FAIL;
        void apply(CompletableFuture<Void> callerWait) throws Exception {
            switch (this) {
                case CANCEL -> assertThat(callerWait.cancel(true)).isTrue();
                case TIMEOUT -> {
                    callerWait.orTimeout(0, TimeUnit.MILLISECONDS);
                    Throwable timeout = callerWait
                        .handle((ignored, failure) -> failure)
                        .get(5, TimeUnit.SECONDS);
                    assertThat(timeout).isInstanceOf(TimeoutException.class);
                }
                case COMPLETE -> assertThat(callerWait.complete(null)).isTrue();
                case FAIL -> assertThat(callerWait.completeExceptionally(
                        new IllegalStateException("caller stopped waiting")))
                    .isTrue();
            }
        }
    }

    private static final class StartedSpans implements SpanProcessor {
        private final CountDownLatch bothStarted = new CountDownLatch(2);
        private final Map<String, ReadWriteSpan> spans = new ConcurrentHashMap<>();

        @Override
        public void onStart(Context parentContext, ReadWriteSpan span) {
            if ((span.getName().equals(RUN_SPAN) || span.getName().equals(MODEL_SPAN))
                    && spans.putIfAbsent(span.getName(), span) == null) {
                bothStarted.countDown();
            }
        }

        @Override
        public boolean isStartRequired() {
            return true;
        }

        @Override
        public void onEnd(ReadableSpan span) {}

        @Override
        public boolean isEndRequired() {
            return false;
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode forceFlush() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
