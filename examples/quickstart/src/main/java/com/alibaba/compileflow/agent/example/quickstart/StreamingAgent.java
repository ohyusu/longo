package com.alibaba.compileflow.agent.example.quickstart;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.event.AgentEventCodes;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.core.AgentRunners;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Streaming example using the same replayable event surface as logs and UIs. */
public final class StreamingAgent {

    private StreamingAgent() {
    }

    public static StreamingRun run() {
        var agent = Agent.builder()
                .id("streaming-text")
                .instructions("Stream a greeting.")
                .model(new StreamingModel())
                .build();
        try (var runner = AgentRunners.local()) {
            var handle = runner.start(
                    agent, AgentRequest.text("greet me"));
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
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            eventSink.accept(new ModelStreamEvent.OutputTextDelta("Hello"));
            eventSink.accept(new ModelStreamEvent.OutputTextDelta(" stream"));
            return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(
                            MessageId.of("stream_answer"),
                            "Hello stream",
                            List.of())));
        }
    }

    private static final class DeltaSubscriber
            implements Flow.Subscriber<AgentEvent> {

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
