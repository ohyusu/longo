package io.github.ohyusu.longo.example.quickstart;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.core.AgentRunners;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Streaming example using the same replayable event surface as logs and UIs.
 */
public final class StreamingAgent {
    private StreamingAgent() {
    }

    public static StreamingRun run() {
        var agent =
                Agent
            .builder()
            .id("streaming-text")
            .instructions("Stream a greeting.")
            .model(new StreamingModel())
            .build();
        try (var runner = AgentRunners.create()) {
            var handle = runner.start(agent, AgentRequest.text("greet me"));
            DeltaSubscriber subscriber = new DeltaSubscriber();
            handle.events().subscribe(subscriber);
            AgentResult result = handle.await();
            subscriber.await();
            return new StreamingRun(result, subscriber.deltas());
        }
    }

    public static void main(String[] args) {
        StreamingRun run = run();
        run.deltas().forEach(System.out::print);
        System.out.println("\nfinal=" + run.result().text());
    }

    public record StreamingRun(AgentResult result, List<String> deltas) {
        public StreamingRun {
            deltas = List.copyOf(deltas);
        }
    }

    private static final class StreamingModel implements AgentModel {
        @Override
        public String id() {
            return "example:streaming";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            eventSink.accept(new ModelStreamEvent.OutputTextDelta("Hello"));
            eventSink.accept(new ModelStreamEvent.OutputTextDelta(" stream"));
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "stream_answer"), "Hello stream", List.of())));
        }
    }

    private static final class DeltaSubscriber implements Flow.Subscriber<AgentEvent> {
        private final List<String> deltas = new CopyOnWriteArrayList<>();
        private final CountDownLatch terminal = new CountDownLatch(1);

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(AgentEvent event) {
            if (event.code().equals(AgentEventCodes.MODEL_DELTA)) {
                deltas.add(event.attributes().get("text"));
            }
        }

        @Override
        public void onError(Throwable throwable) {
            terminal.countDown();
        }

        @Override
        public void onComplete() {
            terminal.countDown();
        }

        private void await() {
            try {
                if (!terminal.await(1, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Event stream did not complete");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted", interrupted);
            }
        }

        private List<String> deltas() {
            return List.copyOf(deltas);
        }
    }
}
