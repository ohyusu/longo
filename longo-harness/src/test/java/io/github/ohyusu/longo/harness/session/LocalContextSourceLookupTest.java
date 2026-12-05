package io.github.ohyusu.longo.harness.session;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.step.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Exercises the real source resolver and retained lineage; it does not inspect index internals. */
class LocalContextSourceLookupTest {
    @Test
    void retainedSubsetKeepsConversationOrderAndIgnoresTransientSystemIds() throws Exception {
        try (Fixture f = new Fixture()) {
            synchronized (f.session.lock) {
                var first = f.message("first", StepSourceEvidence.NONE);
                var middle = f.message("middle", f.evidence(first));
                var last = f.message("last", f.evidence(middle));
                var conversation = List.of(
                        AgentMessage.system(MessageId.of("new-system-id"), "Answer"),
                        last, first);
                long revision = f.session.revision;
                long allocated = f.session.memoryEvidenceAllocated;
                var materials = new LinkedHashSet<>(f.session.privateEvidence.keySet());

                var prepared = f.prepare(conversation);

                assertEquals(conversation, prepared.context().conversation());
                assertEquals(List.of(last.id(), first.id()),
                        prepared.evidence().history().stream()
                                .map(MessageSourceLineage::messageId).toList());
                assertEquals(List.of(f.lineage(last), f.lineage(first)),
                        prepared.evidence().history());
                assertTrue(prepared.evidence().claims().isEmpty());
                assertTrue(prepared.evidence().operations().isEmpty());
                assertEquals(revision, f.session.revision);
                assertEquals(allocated, f.session.memoryEvidenceAllocated);
                assertEquals(materials, f.session.privateEvidence.keySet());
                assertEquals(1, f.providerCalls.get());
            }
        }
    }

    @Test
    void missingEntryOrOwnedLineageIsRejectedWithoutNewProvider() throws Exception {
        for (boolean removeLineage : List.of(false, true)) {
            try (Fixture f = new Fixture()) {
                synchronized (f.session.lock) {
                    var message = f.message("selected", StepSourceEvidence.NONE);
                    if (removeLineage) f.session.memoryLineage.remove(message.id());
                    else f.session.committed.removeIf(e -> e.message().id().equals(message.id()));
                    long revision = f.session.revision;
                    long allocated = f.session.memoryEvidenceAllocated;
                    var failure = assertThrows(SessionAppendRejectedException.class,
                            () -> f.prepare(List.of(message)));
                    assertEquals("context.provenance-unavailable", failure.reasonCode());
                    assertEquals(revision, f.session.revision);
                    assertEquals(allocated, f.session.memoryEvidenceAllocated);
                    assertEquals(1, f.providerCalls.get());
                }
            }
        }
    }

    @Test
    void duplicateCommittedIdentityStillFailsClosed() throws Exception {
        for (boolean duplicateMessageId : List.of(false, true)) {
            try (Fixture f = new Fixture()) {
                synchronized (f.session.lock) {
                    var original = f.message("original", StepSourceEvidence.NONE);
                    var entry = f.session.committed.get(f.session.committed.size() - 1);
                    var duplicate = new SessionEntry(
                            duplicateMessageId ? entry.sequence() + 1 : entry.sequence(),
                            RunId.of("duplicate-run"),
                            duplicateMessageId ? original
                                    : AgentMessage.assistant(MessageId.of("other-id"), "other", List.of()),
                            f.session.now(), Map.of());
                    // Keep the original owner-minted lineage intact. The source lookup must retain
                    // first-match semantics; the independent lineage walker rejects the ambiguity.
                    f.session.committed.add(duplicate);
                    var failure = assertThrows(SessionAppendRejectedException.class,
                            () -> f.prepare(List.of(original)));
                    assertEquals("context.provenance-unavailable", failure.reasonCode());
                    assertEquals(1, f.providerCalls.get());
                }
            }
        }
    }

    @Test
    void laterPreparationRechecksRetainedAncestorBytes() throws Exception {
        try (Fixture f = new Fixture()) {
            synchronized (f.session.lock) {
                var ancestor = f.message("ancestor", StepSourceEvidence.NONE);
                var selected = f.message("selected", f.evidence(ancestor));
                assertEquals(List.of(f.lineage(selected)), f.prepare(List.of(selected)).evidence().history());

                // The selected message and its own proof remain intact; only a transitive
                // ancestor's retained bytes disappear after the first successful preparation.
                f.session.privateEvidence.remove(f.lineage(ancestor).materialRef());
                var failure = assertThrows(SessionAppendRejectedException.class,
                        () -> f.prepare(List.of(selected)));
                assertEquals("memory.provenance-unavailable", failure.reasonCode());
                assertEquals(1, f.providerCalls.get());
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicInteger providerCalls = new AtomicInteger();
        final CountDownLatch providerEntered = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> pending = new CompletableFuture<>();
        final AgentSession session;
        final AgentSession.TurnEntry turn;
        final HarnessStepContext original;

        Fixture() throws Exception {
            AgentModel model = new AgentModel() {
                public String id() { return "source-lookup-model"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    providerCalls.incrementAndGet();
                    providerEntered.countDown();
                    return pending;
                }
            };
            var agent = Agent.builder().id("source-lookup").instructions("Answer").model(model).build();
            session = new AgentSession(agent, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 8);
            var sources = new ContextRetrievalBinding("source", "g1", query -> true,
                    query -> { throw new AssertionError("No source I/O is permitted"); },
                    (query, document) -> true, (query, document) -> 1);
            var options = ContextOptions.of(
                    List.of(new ContextOptions.SummaryPolicy("summary", "g1", "Summarize", policy -> true)),
                    List.of(new ContextOptions.RetrievalPolicy("retrieval", "g1", List.of(sources), policy -> true)));
            session.contextWork = new LocalContextOperations(session, options);
            session.profile = EffectiveProfile.withContextOperations(session.profile, options.limits());
            session.initializeMemory();
            var receipt = session.submit("original input", "source-lookup-origin");
            if (!providerEntered.await(5, TimeUnit.SECONDS)) {
                session.close();
                throw new AssertionError("The original source-bound provider did not start");
            }
            synchronized (session.lock) {
                turn = session.turns.get(receipt.targetTurn().orElseThrow().turnId());
                original = Objects.requireNonNull(turn.contextPrepared).context();
            }
        }

        AgentMessage message(String id, StepSourceEvidence source) {
            var message = AgentMessage.assistant(MessageId.of(id), id, List.of());
            var entry = new SessionEntry(session.committed.size() + 1L, RunId.of("run-" + id),
                    message, session.now(), Map.of());
            var material = InternalMaterialCodec.encode(source.fields(), 4_194_304);
            session.privateEvidence.put(material.digest(), material.bytes());
            session.memoryLineageSlots.merge(material.digest(), 1, Integer::sum);
            session.memoryLineage.put(message.id(), LocalMemorySources.committed(session, entry, material.digest()));
            session.committed.add(entry);
            return message;
        }

        MessageSourceLineage lineage(AgentMessage message) {
            return session.memoryLineage.get(message.id()).value();
        }

        StepSourceEvidence evidence(AgentMessage ancestor) {
            return new StepSourceEvidence(List.of(), List.of(), List.of(lineage(ancestor)), List.of());
        }

        PreparedSourceContext prepare(List<AgentMessage> conversation) {
            var context = HarnessStepContext.builder(original.agentId(), original.runId(),
                            original.turnId(), original.deadline())
                    .sessionId(original.sessionId().orElseThrow())
                    .providerTurnNumber(original.providerTurnNumber())
                    .conversation(conversation)
                    .priorUserMessageIds(original.priorUserMessageIds())
                    .cumulativeUsage(original.cumulativeUsage())
                    .requestMetadata(original.requestMetadata())
                    .runLimits(original.runLimits())
                    .cancellationToken(original.cancellationToken())
                    .build();
            return session.contextWork.sources(turn).prepare(context);
        }

        public void close() {
            session.close();
            pending.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("lookup-cleanup"), "done", List.of())));
        }
    }
}
