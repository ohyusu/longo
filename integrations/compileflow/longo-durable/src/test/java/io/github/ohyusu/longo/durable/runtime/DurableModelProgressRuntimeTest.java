package io.github.ohyusu.longo.durable.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.progress.DurableModelProgress;
import io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class DurableModelProgressRuntimeTest {
    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ModelResponse RESPONSE = ModelResponse.completed(
            AgentMessage.assistant(MessageId.of("answer"), "committed provider response", List.of()));

    @Test void defaultBindingStreamsOnTheActualProviderPathAndSlowDisplayCannotDelayItsResult() throws Exception {
        var observerEntered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var observedContext = new AtomicReference<ModelCallContext>();
        var batches = new CopyOnWriteArrayList<DurableModelProgress>();
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            batches.add(batch);
            if (batches.size() == 1) { observerEntered.countDown(); await(release); }
            if (batch.observationClosed()) ended.countDown();
        })) {
            var model = model((context, sink) -> {
                observedContext.set(context);
                sink.accept(new ModelStreamEvent.OutputTextDelta("preview"));
                await(observerEntered);
                for (int i = 0; i < 100; i++) sink.accept(new ModelStreamEvent.OutputTextDelta("x".repeat(8_192)));
                return CompletableFuture.completedFuture(RESPONSE);
            });
            var fixture = fixture(model, delivery, Optional.empty());
            var observed = assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> fixture.bridge.invokeProvider(fixture.pending, "provider-original"));
            assertEquals(AgentObservationCodec.encodeResponse(RESPONSE), observed.providerResponse());
            assertEquals(1, release.getCount(), "The final Provider result must not wait for display delivery");
            release.countDown();
            assertTrue(ended.await(2, TimeUnit.SECONDS));
            assertTrue(batches.get(batches.size() - 1).truncated());
            assertTrue(batches.stream().allMatch(batch -> batch.runId().equals(observedContext.get().runId())
                    && batch.turnId().equals(observedContext.get().turnId())
                    && batch.effectId().equals("provider-original")));
            var finalFrame = fixture.bridge.reduceProvider(observed);
            assertTrue(finalFrame.done());
        } finally { release.countDown(); }
    }

    @Test void throwingObserverCannotReplaceTheOriginalProviderResult() {
        var observerEntered = new CountDownLatch(1);
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            observerEntered.countDown();
            throw new IllegalStateException("display failed");
        })) {
            var fixture = fixture(model((context, progress) -> {
                progress.accept(new ModelStreamEvent.OutputTextDelta("preview"));
                await(observerEntered);
                return CompletableFuture.completedFuture(RESPONSE);
            }), delivery, Optional.empty());
            var observed = assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> fixture.bridge.invokeProvider(fixture.pending, "provider-original"));
            assertEquals(AgentObservationCodec.encodeResponse(RESPONSE), observed.providerResponse());
            assertTrue(fixture.bridge.reduceProvider(observed).done());
        }
    }

    @Test void timeoutClosesProgressButDoesNotCancelOrInventAnOutcomeForTheOriginalProvider() throws Exception {
        var sink = new AtomicReference<Consumer<ModelStreamEvent>>();
        var response = new CompletableFuture<ModelResponse>();
        var ended = new CountDownLatch(1);
        var batches = new CopyOnWriteArrayList<DurableModelProgress>();
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            batches.add(batch);
            if (batch.observationClosed()) ended.countDown();
        })) {
            var fixture = fixture(model((context, progress) -> {
                sink.set(progress);
                progress.accept(new ModelStreamEvent.OutputTextDelta("before timeout"));
                return response;
            }), delivery, Optional.of(Duration.ofMillis(20)));
            var failure = assertThrows(ModelExecutionException.class,
                    () -> fixture.bridge.invokeProvider(fixture.pending, "provider-original"));
            assertEquals(ModelFailureKind.UNKNOWN, failure.kind());
            assertFalse(response.isCancelled());
            assertTrue(ended.await(2, TimeUnit.SECONDS));
            int delivered = batches.size();
            sink.get().accept(new ModelStreamEvent.OutputTextDelta("late"));
            response.complete(RESPONSE);
            assertEquals(delivered, batches.size());
            assertTrue(fixture.pending.providerResponse().isEmpty());
        }
    }

    @Test void observationResourcesAreExcludedFromSemanticDeploymentIdentityAndCanBeDisconnected() {
        var model = model((context, sink) -> {
            sink.accept(new ModelStreamEvent.OutputTextDelta("display"));
            return CompletableFuture.completedFuture(RESPONSE);
        });
        try (var first = new DurableModelProgressDelivery(batch -> { throw new IllegalStateException("offline"); });
                var second = new DurableModelProgressDelivery(batch -> {})) {
            var agent = Agent.builder().id("progress").version("1").instructions("Answer").model(model).build();
            var base = DurableModelBinding.agentDefault(agent, "a".repeat(64));
            var attached = base.withProgress(first).withResponseWindow(Duration.ofSeconds(1));
            assertSame(base.executor(), attached.executor());
            assertSame(first, attached.progress().orElseThrow());
            assertEquals(DurableAgentBindingIdentity.create(deployment(agent, base)).digest(),
                    DurableAgentBindingIdentity.create(deployment(agent, base.withProgress(first))).digest());
            assertEquals(DurableAgentBindingIdentity.create(deployment(agent, base)).digest(),
                    DurableAgentBindingIdentity.create(deployment(agent, base.withProgress(second))).digest());
            first.close();
            var fixture = fixture(model, first, Optional.empty());
            var observed = fixture.bridge.invokeProvider(fixture.pending, "provider-original");
            assertEquals(AgentObservationCodec.encodeResponse(RESPONSE), observed.providerResponse());
        }
    }

    private static Fixture fixture(AgentModel model, DurableModelProgressDelivery delivery, Optional<Duration> window) {
        var agent = Agent.builder().id("progress").version("1").instructions("Answer").model(model).build();
        var binding = DurableModelBinding.agentDefault(agent, "a".repeat(64)).withProgress(delivery);
        if (window.isPresent()) binding = binding.withResponseWindow(window.orElseThrow());
        var deployment = deployment(agent, binding);
        var bridge = new DurableAgentActionBridge(digest -> Optional.of(deployment), CLOCK);
        var frame = DurableAgentProcess.initialFrame(deployment, AgentRequest.text("go"),
                RunId.of("00000000-0000-0000-0000-000000000003"), NOW);
        frame = bridge.prepareStep(frame);
        frame = bridge.materializeStep(frame, "materialize");
        return new Fixture(bridge, bridge.admitStep(frame));
    }

    private static DurableAgentDeployment deployment(Agent agent, DurableModelBinding binding) {
        return new DurableAgentDeployment(agent, AgentHarness.builder().clock(CLOCK).build(), "0".repeat(64),
                List.of(binding), List.of(), new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }

    private static AgentModel model(Dispatch dispatch) {
        return new AgentModel() {
            @Override public String id() { return "progress-model"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) { return dispatch.generate(context, sink); }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out waiting for observer test boundary");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private record Fixture(DurableAgentActionBridge bridge, DurableAgentFrame pending) {}
    @FunctionalInterface private interface Dispatch {
        CompletionStage<ModelResponse> generate(ModelCallContext context, Consumer<ModelStreamEvent> sink);
    }
}
