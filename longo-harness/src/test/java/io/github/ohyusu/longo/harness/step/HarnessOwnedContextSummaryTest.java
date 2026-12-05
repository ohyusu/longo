package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextSummaryCandidate;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HarnessOwnedContextSummaryTest {
    private static final Instant NOW = Instant.parse("2026-10-27T00:00:00Z");
    private static final String MATERIAL = "sha256:" + "a".repeat(64);
    private static final String MANIFEST = "sha256:" + "b".repeat(64);
    private static final MessageId SUMMARY_ID = MessageId.of("owned-summary");
    private static final List<AgentMessage> ORIGINAL = List.of(
            AgentMessage.system(MessageId.of("system"), "exact runtime authority"),
            AgentMessage.user(MessageId.of("old-user"), "original user fact"),
            AgentMessage.assistant(MessageId.of("old-answer"), "original answer", List.of()),
            AgentMessage.user(MessageId.of("new-user"), "new append-only suffix"));
    private static final AgentRequest REQUEST = new AgentRequest(List.of(ORIGINAL.get(3)), Map.of("request", "same"));
    private static final CancellationToken TOKEN = () -> false;

    @Test
    void actualSnapshotUsesSummaryAndSuffixBeforeContributorsAndBindsOriginalSources() {
        ContextSummaryCandidate candidate = candidate(ORIGINAL.subList(0, 3), "exact summary");
        ContextOperationEvidence operation = operation("original-operation", 1, candidate);
        MessageSourceLineage lineage = new MessageSourceLineage(ORIGINAL.get(2).id(),
                SourceMessageDigests.messageDigest(ORIGINAL.get(2)), MATERIAL, List.of(), true, false);
        StepSourceEvidence evidence = new StepSourceEvidence(List.of(), List.of(), List.of(lineage), List.of(),
                List.of(operation));
        AtomicReference<HarnessStepContext> contributorInput = new AtomicReference<>();
        AgentHarness harness = harnessBuilder().contextContributor(new ContextContributor() {
            public ContributionIdentity identity() { return ContributionIdentity.of("ordinary", "1"); }
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                contributorInput.set(context);
                return CompletableFuture.completedFuture(List.of(ContextItem.builder("new", "new contribution", NOW).build()));
            }
        }).build();
        Capture source = new Capture(context -> new PreparedSourceContext(context,
                List.of(new ResolvedContextItem(ContributionIdentity.of("retained", "1"),
                        ContextItem.builder("memory", "retained contribution", NOW).build())),
                evidence, Optional.of(new OwnedContextSummary(candidate, operation))));

        RunStepBinding binding = materialize(harness, source);
        HarnessStepSnapshot snapshot = source.snapshot;
        List<AgentMessage> messages = snapshot.providerRequest().messages();
        assertThat(messages).hasSize(5);
        assertThat(messages.get(0)).isSameAs(ORIGINAL.get(0));
        assertThat(messages.get(1).id()).isEqualTo(SUMMARY_ID);
        assertThat(messages.get(1).role()).isEqualTo(MessageRole.CONTEXT);
        assertThat(messages.get(1).requireTextOnly()).isEqualTo("exact summary");
        assertThat(messages.get(1).metadata()).isEmpty();
        assertThat(messages.get(2)).isSameAs(ORIGINAL.get(3));
        assertThat(messages.get(3).requireTextOnly()).isEqualTo("retained contribution");
        assertThat(messages.get(4).requireTextOnly()).isEqualTo("new contribution");
        assertThat(contributorInput.get().conversation()).containsExactlyElementsOf(messages.subList(0, 3));
        assertThat(contributorInput.get().sessionId()).contains(SessionId.of("session"));
        assertThat(contributorInput.get().cancellationToken()).isSameAs(TOKEN);
        assertThat(source.prepared.context().conversation()).containsExactlyElementsOf(ORIGINAL);
        assertThat(source.bound).isSameAs(source.prepared);
        assertThat(snapshot.sourceEvidence()).isSameAs(evidence);
        assertThat(snapshot.sourceEvidence().history()).containsExactly(lineage);
        assertThat(snapshot.sourceEvidence().operations()).containsExactly(operation);
        assertThat(binding.snapshotIdentity()).isEqualTo(snapshot.digest());
        assertThat(binding.modelRequest()).isEqualTo(snapshot.providerRequest());
        assertThat(binding.authority()).isSameAs(source.permit);
    }

    @Test
    void originalOperationAndContextRevisionChangeSnapshotIdentityWithoutChangingRequest() {
        ContextSummaryCandidate candidate = candidate(ORIGINAL.subList(0, 3), "same summary");
        AgentHarness harness = harnessBuilder().build();
        Capture first = source(candidate, operation("first-operation", 1, candidate));
        Capture second = source(candidate, operation("second-operation", 2, candidate));
        materialize(harness, first);
        materialize(harness, second);
        assertThat(first.snapshot.providerRequest()).isEqualTo(second.snapshot.providerRequest());
        assertThat(first.snapshot.digest()).isNotEqualTo(second.snapshot.digest());
        assertThat(first.snapshot.sourceEvidence().fields()).containsEntry("format", "cfa.step-source/1")
                .containsEntry("operations", List.of(first.snapshot.sourceEvidence().operations().get(0).fields()));
        assertThat(first.snapshot.sourceEvidence().isEmpty()).isFalse();
    }

    @Test
    void emptyOperationsHaveCurrentGrammarAndKeepUnprojectedRequestAndIdentity() {
        StepSourceEvidence empty = new StepSourceEvidence(List.of(), List.of(), List.of(), List.of());
        assertThat(new String(InternalMaterialCodec.encode(empty.fields(), 4096).bytes(), StandardCharsets.UTF_8))
                .isEqualTo("{\"claims\":[],\"format\":\"cfa.step-source/1\",\"history\":[],\"omitted\":[],\"operations\":[],\"sources\":[]}");
        assertThat(empty.operations()).isEmpty();
        assertThat(empty.isEmpty()).isTrue();
        AgentHarness harness = harnessBuilder().build();
        Capture source = new Capture(context -> new PreparedSourceContext(context, List.of(), empty));
        RunStepBinding bridged = materialize(harness, source);
        HarnessStepSnapshot direct = harness.materializeStep(agent(), source.prepared.context())
                .toCompletableFuture().join();
        assertThat(source.prepared.ownedProjection()).isEmpty();
        assertThat(source.snapshot.providerRequest().messages()).containsExactlyElementsOf(ORIGINAL);
        assertThat(bridged.modelRequest()).isEqualTo(direct.providerRequest());
        assertThat(bridged.snapshotIdentity()).isEqualTo(direct.digest());
        assertThat(source.snapshot.sourceEvidence().digest()).isEqualTo(StepSourceEvidence.NONE.digest());
    }

    @Test
    void missingTypedOperationMismatchedSummaryAndChangedPrefixAreRejected() {
        ContextSummaryCandidate candidate = candidate(ORIGINAL.subList(0, 3), "summary");
        ContextOperationEvidence operation = operation("original-operation", 1, candidate);
        Capture missing = new Capture(context -> new PreparedSourceContext(context, List.of(), StepSourceEvidence.NONE,
                Optional.of(new OwnedContextSummary(candidate, operation))));
        assertThatThrownBy(() -> materialize(harnessBuilder().build(), missing))
                .hasRootCauseMessage("Owned summary operation is absent from Step source evidence");
        assertThat(missing.bound).isNull();
        assertThatThrownBy(() -> new OwnedContextSummary(candidate(ORIGINAL.subList(0, 3), "other text"), operation))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("typed operation evidence");
        List<AgentMessage> changedPrefix = new ArrayList<>(ORIGINAL.subList(0, 3));
        changedPrefix.set(1, AgentMessage.user(ORIGINAL.get(1).id(), "same ID changed source"));
        ContextSummaryCandidate changed = candidate(changedPrefix, "summary");
        assertThatThrownBy(() -> new OwnedContextSummary(changed, operation))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("typed operation evidence");
        Capture stale = source(changed, operation("stale-operation", 1, changed));
        assertThatThrownBy(() -> materialize(harnessBuilder().build(), stale))
                .hasRootCauseMessage("Summary source prefix no longer matches");
        assertThat(stale.bound).isNull();
    }

    @Test
    void explicitOwnedProjectionCannotRelaxOriginalSourceResolversUserAndSystemRules() {
        for (int index : List.of(0, 1)) {
            List<AgentMessage> rewritten = new ArrayList<>(ORIGINAL);
            rewritten.set(index, index == 0
                    ? AgentMessage.system(ORIGINAL.get(index).id(), "rewritten SYSTEM")
                    : AgentMessage.user(ORIGINAL.get(index).id(), "rewritten USER"));
            ContextSummaryCandidate candidate = candidate(rewritten.subList(0, 3), "summary");
            ContextOperationEvidence operation = operation("original-operation", 1, candidate);
            Capture source = new Capture(context -> new PreparedSourceContext(copy(context, rewritten), List.of(),
                    evidence(operation), Optional.of(new OwnedContextSummary(candidate, operation))));
            assertThatThrownBy(() -> materialize(harnessBuilder().build(), source))
                    .hasRootCauseMessage("Source preparation may only omit verified derived history");
            assertThat(source.bound).isNull();
        }
    }

    @Test
    void operationClosureIsBoundedAndDuplicateOriginalIdentitiesAreRejected() {
        ContextSummaryCandidate candidate = candidate(ORIGINAL.subList(0, 3), "summary");
        List<ContextOperationEvidence> operations = IntStream.range(0, 17).mapToObj(index ->
                ContextOperationEvidence.of(CommandRef.of("scope", "operation-" + index), MATERIAL, MANIFEST,
                        index + 1, MessageId.of("summary-" + index), candidate)).toList();
        assertThat(new StepSourceEvidence(List.of(), List.of(), List.of(), List.of(), operations.subList(0, 16))
                .operations()).hasSize(16);
        assertThatThrownBy(() -> new StepSourceEvidence(List.of(), List.of(), List.of(), List.of(), operations))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Source closure bound");
        assertThatThrownBy(() -> evidence(operations.get(0), operations.get(0)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate Context operation");
        ContextOperationEvidence retrieval = new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL,
                CommandRef.of("scope", "retrieval"), MATERIAL, MANIFEST, 1, SUMMARY_ID, MATERIAL, List.of());
        assertThat(evidence(retrieval).operations()).containsExactly(retrieval);
        assertThat(retrieval.fields()).containsEntry("kind", "RETRIEVAL");
        assertThatThrownBy(() -> new OwnedContextSummary(candidate, retrieval))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SUMMARY operation");
    }

    private static Capture source(ContextSummaryCandidate candidate, ContextOperationEvidence operation) {
        return new Capture(context -> new PreparedSourceContext(context, List.of(), evidence(operation),
                Optional.of(new OwnedContextSummary(candidate, operation))));
    }

    private static StepSourceEvidence evidence(ContextOperationEvidence... operations) {
        return new StepSourceEvidence(List.of(), List.of(), List.of(), List.of(), List.of(operations));
    }

    private static ContextOperationEvidence operation(String id, long revision, ContextSummaryCandidate candidate) {
        return ContextOperationEvidence.of(CommandRef.of("scope", id), MATERIAL, MANIFEST, revision, SUMMARY_ID, candidate);
    }

    private static ContextSummaryCandidate candidate(List<AgentMessage> source, String text) {
        return ContextSummaryCandidate.fromResponse(source,
                ModelResponse.completed(AgentMessage.assistant(MessageId.of("summary-response"), text, List.of())), 64);
    }

    private static AgentHarness.Builder harnessBuilder() {
        return AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static RunStepBinding materialize(AgentHarness harness, Capture source) {
        return new HarnessStepMaterializer(harness, Optional.of(SessionId.of("session")), Optional.of(source))
                .materialize(agent(), REQUEST, RunId.of("run"), TurnId.of("step"), 1, ORIGINAL,
                        ModelUsage.zero(), NOW.plusSeconds(30), TOKEN).toCompletableFuture().join();
    }

    private static HarnessStepContext copy(HarnessStepContext context, List<AgentMessage> conversation) {
        return HarnessStepContext.builder(context.agentId(), context.runId(), context.turnId(), context.deadline())
                .sessionId(context.sessionId().orElseThrow()).providerTurnNumber(context.providerTurnNumber())
                .conversation(conversation).priorUserMessageIds(context.priorUserMessageIds()).cumulativeUsage(context.cumulativeUsage()).requestMetadata(context.requestMetadata())
                .runLimits(context.runLimits()).cancellationToken(context.cancellationToken()).build();
    }

    private static Agent agent() {
        return Agent.builder().id("owned-context").instructions("exact runtime authority").model(new AgentModel() {
            public String id() { return "no-dispatch"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                throw new AssertionError("Materialization must not dispatch a model");
            }
        }).build();
    }

    private static final class Capture implements StepSourceResolver {
        final Function<HarnessStepContext, PreparedSourceContext> factory;
        PreparedSourceContext prepared;
        PreparedSourceContext bound;
        HarnessStepSnapshot snapshot;
        LocalSourcePermit permit;

        Capture(Function<HarnessStepContext, PreparedSourceContext> factory) { this.factory = factory; }

        public PreparedSourceContext prepare(HarnessStepContext original) {
            prepared = factory.apply(original);
            return prepared;
        }

        public LocalSourcePermit bind(PreparedSourceContext original, HarnessStepSnapshot actual) {
            bound = original;
            snapshot = actual;
            permit = new LocalSourcePermit() {
                public StepSourceEvidence sourceEvidence() { return original.evidence(); }
                public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext context) { return AdmissionDecision.accept(); }
                public AdmissionDecision observeProvider(ModelResponse response) { return AdmissionDecision.accept(); }
                public AdmissionDecision admitTool(ToolInvocation invocation, ToolExecutionContext context) { return AdmissionDecision.accept(); }
                public AdmissionDecision beforeCausalAppend(CausalBoundary boundary, List<SessionEntry> entries) { return AdmissionDecision.accept(); }
            };
            return permit;
        }
    }
}
