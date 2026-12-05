package example;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.progress.DurableModelProgress;
import io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Independent public-artifact consumer of the Durable model adapter boundary.
 * No database, network credential, internal package, or testkit is required.
 * DurableAgentHost opens/closes the same observation scope automatically.
 */
public final class DurableProgressMain {
    public static void main(String[] args) throws Exception {
        var closed = new CountDownLatch(1);
        var latest = new AtomicReference<DurableModelProgress>();
        var text = new CopyOnWriteArrayList<String>();
        AgentModel model = new AgentModel() {
            @Override public String id() { return "public-progress-example"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> progress) {
                progress.accept(new ModelStreamEvent.OutputTextDelta("Tentative "));
                progress.accept(new ModelStreamEvent.OutputTextDelta("preview"));
                return CompletableFuture.completedFuture(ModelResponse.completed(
                        AgentMessage.assistant(MessageId.of("final"), "Final provider response", List.of())));
            }
        };
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            latest.set(batch);
            batch.events().forEach(event -> {
                if (event instanceof ModelStreamEvent.OutputTextDelta delta) text.add(delta.text());
            });
            if (batch.observationClosed()) closed.countDown();
        })) {
            var binding = DurableModelBinding.manual(
                    new ResolvedModel(ContributionIdentity.of("example.provider", "1"), model), "a".repeat(64))
                    .withProgress(delivery);
            var context = new ModelCallContext(RunId.of("example-run"), TurnId.of("example-turn"),
                    Instant.now().plusSeconds(10), () -> false);
            var attempt = new DurableEffectContext("example-effect", context.deadline());
            ModelResponse finalResponse;
            // Only this isolated adapter smoke example opens the scope itself.
            // Applications attach withProgress(delivery); DurableAgentHost owns this try/finally.
            try (var progress = binding.openProgress(context, attempt)) {
                finalResponse = binding.executor().execute(new ModelRequest(
                        List.of(AgentMessage.user(MessageId.of("input"), "demonstrate progress")), List.of(), Map.of()),
                        context, attempt, progress).toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            if (!finalResponse.message().equals(AgentMessage.assistant(
                    MessageId.of("final"), "Final provider response", List.of()))) {
                throw new AssertionError("Progress changed the authoritative response");
            }
            // Bounded wait only verifies this example's observer; it is never a result-adoption condition.
            if (!closed.await(2, TimeUnit.SECONDS) || !"Tentative preview".equals(String.join("", text))) {
                throw new AssertionError("Public progress consumer was not connected");
            }
            var observed = latest.get();
            if (!observed.runId().equals(context.runId()) || !observed.turnId().equals(context.turnId())
                    || !observed.effectId().equals(attempt.effectId()) || observed.truncated()) {
                throw new AssertionError("Original dispatch correlation was lost");
            }
            System.out.println("PASS: public artifact progress, original identities, final response and owned lifecycle");
        }
    }
}
