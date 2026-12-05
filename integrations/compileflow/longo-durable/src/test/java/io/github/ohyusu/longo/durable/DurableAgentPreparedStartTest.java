package io.github.ohyusu.longo.durable;

import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.node.ObjectNode;
import java.util.concurrent.CompletionStage;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.run.ActiveWorkSummary;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunControl;
import com.alibaba.compileflow.durable.api.run.ProcessRunControlState;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessRef;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CompletableFuture;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class DurableAgentPreparedStartTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final String ARTIFACT = "e".repeat(64);
    private static final RunId RUN = RunId.of("00000000-0000-0000-0000-000000000099");
    private final TestEvidenceStore evidence = new TestEvidenceStore();
    private final ScriptedModel model = new ScriptedModel("model");
    private final Agent agent =
            Agent.builder().id("prepared-start").version("1").instructions("Answer").model(model).build();
    private final DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
            AgentHarness.builder().clock(clock(NOW)).build(), "0".repeat(64),
            List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
            new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    private final DurableAgentDeploymentSource deployments =
            digest -> digest.value().equals(DurableAgentBindingIdentity.create(deployment).digest())
            ? Optional.of(deployment)
            : Optional.empty();
    private final AtomicInteger starts = new AtomicInteger();
    private Map<String, ?> lastInput;
    private ProcessDefinition lastDefinition;
    private final DurableProcessEngine processes = (DurableProcessEngine) Proxy.newProxyInstance(DurableProcessEngine.class
        .getClassLoader(), new Class<?>[] {DurableProcessEngine.class}, (proxy, method, args) -> {
        if (!method.getName().equals("start") || args == null || args.length != 3) {
            throw new AssertionError("Unexpected Process operation: " + method.getName());
        }
        starts.incrementAndGet();
        lastDefinition = (ProcessDefinition) args[1];
        lastInput = (Map<String, ?>) args[2];
        return new ProcessRun((ProcessRunId) args[0], ProcessRef.DEFAULT_NAMESPACE, lastDefinition.code(), null,
                ProcessRunStatus.RUNNABLE, new ProcessRunControl(ProcessRunControlState.ACTIVE, 0),
                ActiveWorkSummary.NONE, NOW, null, null, null, null, NOW, NOW, null);
    });

    @Test
    void serializedPreparationSurvivesNewFacadeAndLaterClockWithoutExtendingDeadline() {
        DurableAgentPreparedStart prepared = service(NOW, ARTIFACT).prepare(RUN, deployment, request());
        assertThat(starts).hasValue(0);
        assertThat(model.requests()).isEmpty();
        JsonMapper mapper = JsonMapper.builder().build();
        DurableAgentPreparedStart restored =
                mapper.readValue(mapper.writeValueAsBytes(prepared), DurableAgentPreparedStart.class);
        assertThat(restored).isEqualTo(prepared);
        service(NOW.plusSeconds(86_400), ARTIFACT).start(restored);
        assertThat(starts).hasValue(1);
        assertThat(lastInput.get("continuation")).isEqualTo(prepared.continuation());
        assertThat(lastDefinition).isInstanceOf(ProcessDefinition.Inline.class);
        DurableAgentProcessActions actions = new DurableAgentProcessActions(deployments, evidence, clock(NOW));
        assertThat(actions.frame((DurableAgentContinuation) lastInput.get("continuation")).deadline())
            .isEqualTo(NOW.plus(request().limits().maxDuration()).toString());
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void artifactAndDefinitionMismatchFailBeforeCreatingProcess() {
        DurableAgentPreparedStart prepared = service(NOW, ARTIFACT).prepare(RUN, deployment, request());
        assertThatThrownBy(() -> service(NOW, "f".repeat(64)).start(prepared))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("original");
        DurableAgentPreparedStart changed = new DurableAgentPreparedStart(RUN, prepared.acceptedAt(),
                prepared.deadline(), prepared.bindingDigest(), ARTIFACT, "f".repeat(64), prepared.continuation());
        assertThatThrownBy(() -> service(NOW, ARTIFACT).start(changed))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("original");
        assertThat(starts).hasValue(0);
    }

    @Test
    void admissionCannotReplaceBudgetOriginOrInitialState() {
        DurableAgentService service = service(NOW, ARTIFACT);
        DurableAgentPreparedStart prepared = service.prepare(RUN, deployment, request());
        DurableAgentPreparedStart later = new DurableAgentPreparedStart(RUN, NOW.plusSeconds(1), prepared.deadline(),
                prepared.bindingDigest(), ARTIFACT, prepared.processDefinitionDigest(), prepared.continuation());
        assertThatThrownBy(() -> service.start(later))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("initial");
        DurableAgentProcessActions actions = new DurableAgentProcessActions(deployments, evidence, clock(NOW));
        DurableAgentContinuation materialized = actions.materialize(prepared.continuation(), "prepared-step");
        DurableAgentContinuation forged = new DurableAgentContinuation(RUN.value(), materialized.frameRef(),
                prepared.continuation().route(), prepared.continuation().recoveryPlan(), Map.of());
        DurableAgentPreparedStart progressed = new DurableAgentPreparedStart(RUN, NOW, prepared.deadline(),
                prepared.bindingDigest(), ARTIFACT, prepared.processDefinitionDigest(), forged);
        assertThatThrownBy(() -> service.start(progressed))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("initial");
        assertThat(starts).hasValue(0);
    }

    @Test
    void missingHistoricalBindingOrContentCannotFallBackToCurrentInput() {
        DurableAgentPreparedStart prepared = service(NOW, ARTIFACT).prepare(RUN, deployment, request());
        DurableAgentService missing =
                new DurableAgentService(processes, digest -> Optional.empty(), evidence, clock(NOW), ARTIFACT);
        assertThatThrownBy(() -> missing.start(prepared))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("cannot resolve");
        evidence.content.clear();
        assertThatThrownBy(() -> service(NOW, ARTIFACT).start(prepared)).isInstanceOf(RuntimeException.class);
        assertThat(starts).hasValue(0);
    }

    @Test
    void preparationRequiresExplicitApplicationArtifactIdentity() {
        DurableAgentService unconfigured = new DurableAgentService(processes, deployments, evidence, clock(NOW));
        assertThatThrownBy(() -> unconfigured.prepare(RUN, deployment, request()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("artifact digest");
        assertThat(evidence.content).isEmpty();
        assertThat(starts).hasValue(0);
    }

    @Test
    void preparedSessionHistoryIsRestoredExactlyOnceAndCannotBeRebound() {
        var prior = List.of(AgentMessage.user(MessageId.of("prior-user"), "Earlier question"),
                AgentMessage.assistant(MessageId.of("prior-answer"), "Earlier answer", List.of()));
        var session =
                new DurableAgentSessionBinding(SessionId.of("prepared-session"), new InMemorySessionStore(), 2, prior);
        var bound = new DurableAgentDeployment(agent, deployment.harness(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(), deployment.hostPolicy(),
                session);
        DurableAgentDeploymentSource source =
                digest -> digest.value().equals(DurableAgentBindingIdentity.create(bound).digest())
                ? Optional.of(bound)
                : Optional.empty();
        var preparing = new DurableAgentService(processes, source, evidence, clock(NOW), ARTIFACT);
        var prepared = preparing.prepare(RUN, bound, request());
        var restored = JsonMapper
            .builder()
            .build()
            .readValue(JsonMapper.builder().build().writeValueAsBytes(prepared), DurableAgentPreparedStart.class);
        new DurableAgentService(processes, source, evidence, clock(NOW.plusSeconds(10)), ARTIFACT).start(restored);
        var frame = new DurableAgentProcessActions(source, evidence, clock(NOW)).frame(restored.continuation());
        var messages = DurableAgentStateCodec.decode(frame.agentState(), request().limits()).messages();
        assertThat(messages).hasSize(4);
        assertThat(messages.subList(1, messages.size()))
            .containsExactly(prior.get(0), prior.get(1), request().messages().get(0));
        var changed = new DurableAgentDeployment(agent, deployment.harness(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(), deployment.hostPolicy(),
                new DurableAgentSessionBinding(session.sessionId(), session.store(), 3, prior));
        var wrongHistory =
                new DurableAgentService(processes, digest -> Optional.of(changed), evidence, clock(NOW), ARTIFACT);
        assertThatThrownBy(() -> wrongHistory.start(restored)).isInstanceOf(IllegalArgumentException.class);
        assertThat(starts).hasValue(1);
    }

    @Test
    void invocationHistoryRecoversWithOneReusableDeploymentAndFrozenInputBoundary() {
        var prior = List.of(AgentMessage.user(MessageId.of("prior-user"), "Earlier question"),
                AgentMessage.assistant(MessageId.of("prior-answer"), "Earlier answer", List.of()));
        var history = new DurableAgentInvocationHistory(SessionId.of("pg-session"), 5, prior);
        var prepared = service(NOW, ARTIFACT).prepare(RUN, deployment, request(), NOW, history);
        assertThat(prepared.bindingDigest()).isEqualTo(DurableAgentBindingIdentity.create(deployment).digest());
        var other = service(NOW, ARTIFACT)
            .prepare(RunId.of("00000000-0000-0000-0000-000000000098"), deployment, request(), NOW,
                    new DurableAgentInvocationHistory(SessionId.of("another-session"), 9, prior));
        assertThat(other.bindingDigest()).isEqualTo(prepared.bindingDigest());
        assertThat(other.continuation()).isNotEqualTo(prepared.continuation());
        var restored = JsonMapper
            .builder()
            .build()
            .readValue(JsonMapper.builder().build().writeValueAsBytes(prepared), DurableAgentPreparedStart.class);
        service(NOW.plusSeconds(86_400), ARTIFACT).start(restored);
        var actions = new DurableAgentProcessActions(deployments, evidence, clock(NOW));
        var frame = actions.frame(restored.continuation());
        assertThat(frame.invocationHistory()).isEqualTo(history.descriptor());
        assertThat(frame.deadline()).isEqualTo(prepared.deadline().toString());
        assertThat(DurableAgentStateCodec.decode(frame.agentState(), request().limits()).messages().subList(1, 4))
            .containsExactly(prior.get(0), prior.get(1), request().messages().get(0));
        assertThat(starts).hasValue(1);
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void invocationHistoryProvidesTrustedSessionContextWithoutInstallingAWriter() {
        var observed = new AtomicReference<HarnessStepContext>();
        var contributor = new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("observe-history", "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                observed.set(context);
                return CompletableFuture.completedFuture(List.of());
            }
        };
        var harness = AgentHarness.builder().clock(clock(NOW)).contextContributor(contributor).build();
        var bound = new DurableAgentDeployment(agent, harness, deployment.nativeArtifactDigest(), deployment.models(),
                deployment.tools(), deployment.hostPolicy());
        DurableAgentDeploymentSource source = digest -> Optional.of(bound);
        var request = new AgentRequest(request().messages(), Map.of("sessionId", "untrusted-metadata"));
        var prior = List.of(AgentMessage.user(MessageId.of("earlier"), "Earlier question"));
        var history = new DurableAgentInvocationHistory(SessionId.of("trusted-session"), 1, prior);
        var service = new DurableAgentService(processes, source, evidence, clock(NOW), ARTIFACT);
        var prepared = service.prepare(RUN, bound, request, NOW, history);
        var actions = new DurableAgentProcessActions(source, evidence, clock(NOW));
        var next = actions.materialize(prepared.continuation(), "history-step");
        assertThat(observed.get().sessionId()).contains(history.sessionId());
        assertThat(observed.get().conversation()).containsSubsequence(prior.get(0), request.messages().get(0));
        assertThat(actions.frame(next).invocationHistory()).isEqualTo(history.descriptor());
        assertThat(bound.session()).isEmpty();
        assertThat(model.requests()).isEmpty();
    }

    @Test
    void canonicalFramesRetainExplicitOptionalFieldsAndEvidenceIdentity() {
        var frame = DurableAgentProcess.initialFrame(deployment, request(), RUN, NOW);
        var mapper = JsonMapper
            .builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();
        var json = mapper.valueToTree(frame);
        assertThat(json.get("schemaVersion").asInt()).isEqualTo(DurableAgentFrame.SCHEMA_VERSION);
        assertThat(json.has("invocationHistory")).isTrue();
        assertThat(json.get("invocationHistory").isNull()).isTrue();
        assertThat(json.has("acceptedAt")).isTrue();
        assertThat(json.get("acceptedAt").isNull()).isTrue();
        assertThat(json.get("interactions").isObject()).isTrue();
        var restored = mapper.treeToValue(json, DurableAgentFrame.class);
        assertThat(restored).isEqualTo(frame);
        var documents = new EvidenceDocuments(evidence);
        assertThat(documents.save(restored)).isEqualTo(documents.save(json));
        assertThat(restored.invocationHistory()).isNull();
    }

    @Test
    void invocationHistoryCannotCoexistWithLegacySessionProjection() {
        var session = new DurableAgentSessionBinding(SessionId.of("legacy"), new InMemorySessionStore(), 0, List.of());
        var bound = new DurableAgentDeployment(agent, deployment.harness(), deployment.nativeArtifactDigest(),
                deployment.models(), deployment.tools(), deployment.hostPolicy(), session);
        var history = new DurableAgentInvocationHistory(SessionId.of("pg-session"), 0, List.of());
        assertThatThrownBy(() -> DurableAgentProcess.initialFrame(bound, request(), RUN, NOW, history))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("projection writer");
    }

    @Test
    void alteredHistoryBoundaryAndMissingDescriptorFailBeforeStart() {
        var prior = List.of(AgentMessage.user(MessageId.of("previous-user"), "Earlier question"),
                AgentMessage.assistant(MessageId.of("previous-answer"), "Earlier answer", List.of()));
        var history = new DurableAgentInvocationHistory(SessionId.of("pg-session"), 5, prior);
        var prepared = service(NOW, ARTIFACT).prepare(RUN, deployment, request(), NOW, history);
        var actions = new DurableAgentProcessActions(deployments, evidence, clock(NOW));
        var mapper = JsonMapper.builder().build();
        var json = (ObjectNode) mapper.valueToTree(actions.frame(prepared.continuation()));
        ((ObjectNode) json.get("invocationHistory")).put("initialHistoryMessageCount", 1);
        var forged = actions.initial(mapper.treeToValue(json, DurableAgentFrame.class));
        var changed = new DurableAgentPreparedStart(RUN, prepared.acceptedAt(), prepared.deadline(),
                prepared.bindingDigest(), ARTIFACT, prepared.processDefinitionDigest(), forged);
        assertThatThrownBy(() -> service(NOW, ARTIFACT).start(changed)).isInstanceOf(IllegalArgumentException.class);
        json.remove("invocationHistory");
        assertThatThrownBy(() -> mapper.treeToValue(json, DurableAgentFrame.class)).isInstanceOf(RuntimeException.class);
        assertThat(starts).hasValue(0);
    }

    @Test
    void explicitNullHistoryCannotReclassifyPriorAssistantMessagesAsNewInput() {
        var history = new DurableAgentInvocationHistory(SessionId.of("pg-session"), 5,
                List.of(AgentMessage.user(MessageId.of("prior-user"), "Earlier question"),
                        AgentMessage.assistant(MessageId.of("prior-answer"), "Earlier answer", List.of())));
        var prepared = service(NOW, ARTIFACT).prepare(RUN, deployment, request(), NOW, history);
        var actions = new DurableAgentProcessActions(deployments, evidence, clock(NOW));
        var mapper = JsonMapper.builder().build();
        var altered = (ObjectNode) mapper.valueToTree(actions.frame(prepared.continuation()));
        altered.putNull("invocationHistory");
        var withoutHistory = mapper.treeToValue(altered, DurableAgentFrame.class);
        var changed = new DurableAgentPreparedStart(RUN, prepared.acceptedAt(), prepared.deadline(),
                prepared.bindingDigest(), ARTIFACT, prepared.processDefinitionDigest(), actions.initial(withoutHistory));

        assertThat(changed.continuation().frameRef()).isNotEqualTo(prepared.continuation().frameRef());
        assertThatThrownBy(() -> service(NOW, ARTIFACT).start(changed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("USER role");
        assertThat(starts).hasValue(0);
    }

    @Test
    void explicitNullHistoryCannotReplaceTheOriginalContentAddressedFrame() {
        // A USER-only history can be shaped like a direct request. Its original
        // retained reference, not the JSON shape, proves which input was prepared.
        var history = new DurableAgentInvocationHistory(SessionId.of("pg-session"), 1,
                List.of(AgentMessage.user(MessageId.of("prior-user"), "Earlier question")));
        var prepared = service(NOW, ARTIFACT).prepare(RUN, deployment, request(), NOW, history);
        var actions = new DurableAgentProcessActions(deployments, evidence, clock(NOW));
        var mapper = JsonMapper.builder().build();
        var altered = (ObjectNode) mapper.valueToTree(actions.frame(prepared.continuation()));
        altered.putNull("invocationHistory");
        var withoutHistory = mapper.treeToValue(altered, DurableAgentFrame.class);
        var documents = new EvidenceDocuments(evidence);
        String replacement = documents.save(withoutHistory);
        String original = prepared.continuation().frameRef();
        assertThat(replacement).isNotEqualTo(original);
        evidence.content.put(original, evidence.get(replacement));

        assertThatThrownBy(() -> service(NOW, ARTIFACT).start(prepared))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("digest mismatch");
        assertThat(starts).hasValue(0);
    }

    @Test
    void invocationDescriptorSurvivesStateReplacementWithoutSlicingCompactedMessages() {
        var history = new DurableAgentInvocationHistory(SessionId.of("pg-session"), 5,
                List.of(AgentMessage.user(MessageId.of("prior-user"), "Earlier question"),
                        AgentMessage.assistant(MessageId.of("prior-answer"), "Earlier answer", List.of())));
        var frame = DurableAgentProcess.initialFrame(deployment, request(), RUN, NOW, history);
        var compacted = DurableAgentProcess.initialFrame(deployment, request(), RUN, NOW).agentState();
        var changed = frame.withState(compacted).withCurrentStep(Map.of());
        var documents = new EvidenceDocuments(evidence);
        var restored = documents.read(documents.save(changed), DurableAgentFrame.class);
        assertThat(restored.invocationHistory()).isEqualTo(history.descriptor());
        assertThat(DurableAgentStateCodec.decode(restored.agentState(), request().limits()).messages())
            .isEqualTo(DurableAgentStateCodec.decode(compacted, request().limits()).messages());
    }

    private DurableAgentService service(Instant time, String artifact) {
        return new DurableAgentService(processes, deployments, evidence, clock(time), artifact);
    }

    private static AgentRequest request() {
        return new AgentRequest(List.of(AgentMessage.user(MessageId.of("input-1"), "go")), Map.of("inputId", "input-1"));
    }

    private static Clock clock(Instant time) {
        return Clock.fixed(time, ZoneOffset.UTC);
    }
}
