package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DurableContextMaterializationTest {
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    private static final String REF = "sha256:" + "b".repeat(64);

    @Test void originalMaterializationFeedsRetrievalToActualProviderAndReplaysWithoutSourceLookup() {
        var calls = new AtomicInteger();
        var operation = operation();
        DurableAgentManagedRuntime runtime = new DurableAgentManagedRuntime() {
            @Override public PreparedSourceContext materializationSources(DurableAgentFrame frame, String effectId,
                    HarnessStepContext context) {
                assertEquals("materialize", effectId);
                assertEquals(frame.agentRunId(), context.runId().value());
                calls.incrementAndGet();
                var evidence = new StepSourceEvidence(List.of(), List.of(), List.of(), List.of(), List.of(operation));
                return new PreparedSourceContext(context, List.of(), evidence, Optional.empty(),
                        Optional.of(new OwnedContextRetrieval("exact retrieved source", operation)));
            }
        };
        var fixture = new Fixture(runtime);
        var initial = fixture.initial();
        var materialized = fixture.actions.materialize(initial, "materialize");
        var step = DurableStepEvidence.decode(fixture.actions.frame(materialized).currentStep());
        assertEquals(1, step.schemaVersion());
        assertEquals(List.of(operation), step.sourceEvidence().operations());
        assertEquals(List.of("Answer", "exact retrieved source", "first", "second"),
                step.messages().stream().map(AgentMessage::requireTextOnly).toList());
        assertEquals(AgentMessage.user(MessageId.of("one"), "first"), step.messages().get(2));
        assertEquals(AgentMessage.user(MessageId.of("two"), "second"), step.messages().get(3));
        assertTrue(step.stepDigest().matches("[0-9a-f]{64}"));
        var expected = step.request(fixture.deployment);
        var completed = fixture.actions.provider(materialized, "provider");
        assertEquals(1, fixture.model.requests().size());
        assertEquals(expected, fixture.model.requests().get(0));
        var compact = DurableStepEvidence.decode(fixture.actions.frame(completed).currentStep());
        assertTrue(compact.conversation().isEmpty());
        assertEquals(step.sourceEvidence(), compact.sourceEvidence());
        assertEquals(step.stepDigest(), compact.stepDigest());
        assertEquals(compact, DurableStepEvidence.decode(compact.encode()));
        var replay = new DurableAgentProcessActions(digest -> Optional.of(fixture.deployment), fixture.store,
                Clock.fixed(NOW.plusSeconds(3600), ZoneOffset.UTC), new DurableAgentManagedRuntime() {
                    @Override public PreparedSourceContext materializationSources(DurableAgentFrame f, String e, HarnessStepContext c) {
                        throw new AssertionError("Original materialization must be replayed");
                    }
                });
        assertEquals(materialized, replay.materialize(initial, "materialize"));
        assertEquals(1, calls.get());
        assertEquals(1, fixture.model.requests().size());
    }

    @Test void defaultHookRetainsExplicitEmptySourcesAndExactModelRequest() {
        var fixture = new Fixture(DurableAgentManagedRuntime.PREVIEW);
        var materialized = fixture.actions.materialize(fixture.initial(), "materialize");
        var step = DurableStepEvidence.decode(fixture.actions.frame(materialized).currentStep());
        assertEquals(1, step.schemaVersion());
        assertTrue(step.sourceEvidence().isEmpty());
        assertTrue(step.encode().containsKey("sourceEvidence"));
        var explicit = new DurableStepEvidence(step.schemaVersion(), step.providerTurn(), step.runtimeGeneration(),
                step.runtimeCapabilityDigest(), step.stepDigest(), step.modelProvider(), step.modelId(),
                step.modelOptions(), step.conversation(), step.tools(), step.problems(), StepSourceEvidence.NONE);
        assertEquals(explicit.encode(), step.encode());
        fixture.actions.provider(materialized, "provider");
        assertEquals(List.of("Answer", "first", "second"), fixture.model.requests().get(0).messages().stream()
                .map(AgentMessage::requireTextOnly).toList());
    }

    @Test void sourcesCannotRewriteUserHistoryOrInvocationAuthorityBeforeProviderEntry() {
        for (boolean rewrite : List.of(false, true)) {
            var fixture = new Fixture(new DurableAgentManagedRuntime() {
                @Override public PreparedSourceContext materializationSources(DurableAgentFrame frame, String effect,
                        HarnessStepContext original) {
                    var context = HarnessStepContext.builder(original.agentId(), original.runId(), original.turnId(),
                            rewrite ? original.deadline() : original.deadline().plusSeconds(1))
                            .providerTurnNumber(original.providerTurnNumber()).cumulativeUsage(original.cumulativeUsage())
                            .runLimits(original.runLimits()).requestMetadata(original.requestMetadata())
                            .cancellationToken(original.cancellationToken())
                            .conversation(rewrite ? original.conversation().subList(0, 1) : original.conversation()).build();
                    return new PreparedSourceContext(context, List.of(), StepSourceEvidence.NONE);
                }
            });
            assertThrows(IllegalArgumentException.class, () -> fixture.actions.materialize(fixture.initial(), "materialize"));
            assertTrue(fixture.model.requests().isEmpty());
        }
    }

    private static ContextOperationEvidence operation() {
        var projected = AgentMessage.context(MessageId.of("context-original"), "exact retrieved source", Map.of());
        return new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL, CommandRef.of("scope", "prepare"),
                REF, REF, 1, projected.id(), SourceMessageDigests.messageDigest(projected), List.of());
    }
    private static final class Fixture {
        final TestEvidenceStore store = new TestEvidenceStore();
        final ScriptedModel model = new ScriptedModel("model").enqueue(ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
        final Agent agent = Agent.builder().id("test").version("1").instructions("Answer").model(model).build();
        final DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.of(context -> CompletableFuture.completedFuture(
                        FinalizationDecision.accept())), "c".repeat(64)));
        final DurableAgentProcessActions actions;
        Fixture(DurableAgentManagedRuntime runtime) {
            actions = new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                    Clock.fixed(NOW, ZoneOffset.UTC), runtime);
        }
        DurableAgentContinuation initial() {
            return actions.initial(DurableAgentProcess.initialFrame(deployment,
                    new AgentRequest(List.of(AgentMessage.user(MessageId.of("one"), "first"),
                            AgentMessage.user(MessageId.of("two"), "second")), Map.of()),
                    RunId.of(UUID.randomUUID().toString()), NOW));
        }
    }
}
