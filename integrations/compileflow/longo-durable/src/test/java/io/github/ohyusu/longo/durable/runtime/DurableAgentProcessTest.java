package io.github.ohyusu.longo.durable.runtime;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;

import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionContext;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionProvider;
import com.alibaba.compileflow.engine.ProcessModelType;
import com.alibaba.compileflow.engine.core.source.FlowSource;
import java.util.concurrent.CompletionStage;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentInteractions;
import io.github.ohyusu.longo.durable.protocol.DurableAgentOutcome;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.runtime.DurableAgentRun;
import io.github.ohyusu.longo.durable.runtime.DurableAgentActionBridge;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.admission.DurableAgentWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.admission.FinalizationGate;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.DurableOperatorService;
import com.alibaba.compileflow.durable.api.DurableProcessTooling;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.run.ActiveWorkSummary;
import com.alibaba.compileflow.durable.api.run.ProcessRunControlState;
import com.alibaba.compileflow.durable.api.run.ProcessRunControl;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunPage;
import com.alibaba.compileflow.durable.api.run.ProcessRunQuery;
import com.alibaba.compileflow.durable.api.run.ProcessRunResult;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.runtime.codec.DurableValueSerializer;
import com.alibaba.compileflow.durable.runtime.kernel.ContinuationSnapshot;
import com.alibaba.compileflow.durable.runtime.machine.DurableMachinePlan;
import com.alibaba.compileflow.durable.runtime.machine.DurableProcessCompiler;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessRef;
import com.alibaba.compileflow.engine.AliasRoutingOptions;
import com.alibaba.compileflow.engine.core.model.action.EffectRecovery;
import com.alibaba.compileflow.engine.core.semantic.plan.ActionInvocation;
import com.alibaba.compileflow.engine.core.semantic.plan.ActionPlan;
import com.alibaba.compileflow.engine.core.semantic.plan.IterationPlan;
import com.alibaba.compileflow.engine.core.semantic.plan.ProcessSemanticPlan;
import com.alibaba.compileflow.engine.tbbpm.model.TbbpmModel;
import com.alibaba.compileflow.engine.tbbpm.parser.TbbpmXmlParser;
import com.alibaba.compileflow.engine.tbbpm.semantic.TbbpmSemanticFrontend;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DurableAgentProcessTest {
    private static final Instant NOW = Instant.parse("2026-08-18T00:00:00Z");

    @Test
    void frameDeeplyFreezesPortableStateAtConstruction() {
        List<Object> mutableValues = new ArrayList<>(List.of("before"));
        Map<String, Object> mutableNested = new LinkedHashMap<>();
        mutableNested.put("values", mutableValues);
        Map<String, Object> mutableState = new LinkedHashMap<>();
        mutableState.put("nested", mutableNested);

        DurableAgentFrame frame = new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION, "a".repeat(64), mutableState,
                "run-1", NOW.plusSeconds(60).toString(), AgentRunLimitsCodec.encode(RunLimits.defaults()),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), false, false, 0, Map.of(), 0, Map.of(), Map.of(),
                List.of(), DurableAgentOutcome.active(), null, null, new DurableAgentInteractions(0, Map.of()));

        mutableValues.add("after");
        mutableNested.put("later", true);
        mutableState.put("outside", true);

        assertThat(frame.agentState()).containsOnlyKeys("nested");
        Map<?, ?> frozenNested = (Map<?, ?>) frame.agentState().get("nested");
        List<?> frozenValues = (List<?>) frozenNested.get("values");
        assertThat(frozenNested).isEqualTo(Map.of("values", List.of("before")));
        assertThat(frozenValues).isEqualTo(List.of("before"));
        assertThatThrownBy(frozenNested::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(frozenValues::clear).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void oneStableProcessCarriesOneDynamicToolEffect() {
        TbbpmModel model = TbbpmXmlParser
            .getInstance()
            .parse(FlowSource.of("durable-agent",
                    definitionContent().getBytes(StandardCharsets.UTF_8)));
        ProcessSemanticPlan semantics = new TbbpmSemanticFrontend().compile(model);
        DurableMachinePlan machine = new DurableProcessCompiler().lower(semantics);

        assertThat(DurableAgentProcess.DEFINITION.code()).isEqualTo("durable-agent");
        assertThat(DurableAgentProcess.DEFINITION.resourcePath())
            .isEqualTo("META-INF/longo/processes/durable-agent.tbbpm.xml");
        assertThat(((IterationPlan.While) semantics.requireNode("agentLoop").iteration()).maxIterations()).isEqualTo(
                262_144);
        for (String node : List.of("materialize", "provider", "admission", "tool", "finalization")) {
            ActionPlan effect = (ActionPlan) semantics.requireNode(node).operation();
            assertThat(effect.invocation()).isEqualTo(new ActionInvocation.Bean(
                    DurableAgentProcessActions.BEAN_NAME, DurableAgentProcessActions.class.getName(), node));
            assertThat(effect.effectPolicy().dynamic()).isTrue();
            assertThat(effect.effectPolicy().recoveryPlanVariable()).isEqualTo("recoveryPlan");
            assertThat(effect.effectPolicy().reconcileAction().invocation()).isEqualTo(new ActionInvocation.Bean(
                    DurableAgentProcessActions.BEAN_NAME, DurableAgentProcessActions.class.getName(),
                    "reconcile" + Character.toUpperCase(node.charAt(0)) + node.substring(1)));
            assertThat(machine.requireStep(node)).isInstanceOf(DurableMachinePlan.Step.Effect.class);
        }
        assertThat(machine.requireStep("toolApproval")).isInstanceOf(DurableMachinePlan.Step.Await.class);
        assertThat(definitionContent())
            .contains("metadata=\"effectId\"", "outcomeVariable=\"approvalWait\"")
            .doesNotContain("__cf_effect_attempt", "__cf_effect_id", "outcomeTarget=", "waitResultVariable=", "DurableAgentFrame");
    }

    @Test
    void invocationLimitsRoundTripWithoutChangingProcessIdentity() {
        RunLimits limits =
                RunLimits.builder().maxProviderTurns(7).maxToolCalls(19).maxDuration(Duration.ofMinutes(3)).build();
        Map<String, Object> encoded = AgentRunLimitsCodec.encode(limits);

        assertThat(AgentRunLimitsCodec.decode(encoded)).usingRecursiveComparison().isEqualTo(limits);
        assertThat(DurableAgentProcess.DEFINITION)
            .isEqualTo(ProcessDefinition.classpath(ProcessModelType.TBBPM,
                    "durable-agent", "META-INF/longo/processes/durable-agent.tbbpm.xml"));
    }

    @Test
    void persistedRunLimitsRejectUnknownFractionalAndOverflowingValues() {
        Map<String, Object> valid = AgentRunLimitsCodec.encode(RunLimits.defaults());
        Map<String, Object> unknown = new LinkedHashMap<>(valid);
        unknown.put("futureLimit", 1);
        Map<String, Object> fractional = new LinkedHashMap<>(valid);
        fractional.put("maxProviderTurns", 1.5d);
        Map<String, Object> overflowing = new LinkedHashMap<>(valid);
        overflowing.put("maxProviderTurns", Long.MAX_VALUE);

        assertThatThrownBy(() -> AgentRunLimitsCodec.decode(unknown)).isInstanceOf(
                IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentRunLimitsCodec.decode(fractional)).isInstanceOf(
                IllegalArgumentException.class);
        assertThatThrownBy(() -> AgentRunLimitsCodec.decode(overflowing)).isInstanceOf(
                IllegalArgumentException.class);
    }

    @Test
    void durableFinalizationAcceptCommitsTheFrozenCandidate() {
        Agent agent = finalAnswerAgent("accepted answer");
        DurableAgentDeployment deployment =
                deployment(agent, 1, context -> CompletableFuture.completedFuture(FinalizationDecision.accept()));
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = stagedFinalCandidate(deployment, bridge);

        assertThat(frame.done()).isFalse();
        assertThat(frame.finalizationCandidate()).isNotEmpty();
        assertThat(DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults()).phase())
            .isEqualTo(AgentLoopState.Phase.PROVIDER_PENDING);

        frame = bridge.invokeFinalization(frame, "finalization");
        assertThat(frame.finalizationDecision()).containsEntry("outcome", "ACCEPT");
        frame = bridge.reduceFinalization(frame);

        assertThat(frame.done()).isTrue();
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults()).messages())
            .extracting(AgentMessage::requireTextOnly)
            .contains("accepted answer");
    }

    @Test
    void durableFinalizationContinueCommitsCandidateAndFeedbackForNextTurn() {
        Agent agent = finalAnswerAgent("provisional answer");
        DurableAgentDeployment deployment = deployment(agent, 1, context -> CompletableFuture.completedFuture(FinalizationDecision.continueWith("r"
                + "eview.more-detail", "Add exact evidence")));
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = stagedFinalCandidate(deployment, bridge);

        frame = bridge.invokeFinalization(frame, "finalization");
        frame = bridge.reduceFinalization(frame);

        var continued = DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults());
        assertThat(frame.done()).isFalse();
        assertThat(frame.finalizationCandidate()).isEmpty();
        assertThat(continued.phase())
            .isEqualTo(AgentLoopState.Phase.READY_FOR_PROVIDER);
        assertThat(continued.messages())
            .extracting(AgentMessage::requireTextOnly)
            .endsWith("provisional answer", "Add exact evidence");
        assertThat(continued.messages().get(continued.messages().size() - 1).metadata())
            .containsEntry("runtime.input.kind", "finalization-continuation");
        assertThat(bridge.completeToolBatch(frame)).isEqualTo(frame);
        assertThat(bridge.prepareStep(frame).done()).isFalse();
    }

    @Test
    void durableFinalizationRejectTerminatesWithoutAdmittingCandidate() {
        Agent agent = finalAnswerAgent("rejected answer");
        DurableAgentDeployment deployment = deployment(agent, 1, context -> CompletableFuture.completedFuture(FinalizationDecision.reject("r"
                + "eview.rejected", "Evidence is insufficient")));
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = stagedFinalCandidate(deployment, bridge);

        frame = bridge.invokeFinalization(frame, "finalization");
        frame = bridge.reduceFinalization(frame);

        assertThat(frame.done()).isTrue();
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(frame.outcome().reasonCode()).isEqualTo("review.rejected");
        assertThat(DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults()).messages())
            .extracting(AgentMessage::requireTextOnly)
            .doesNotContain("rejected answer");
    }

    @Test
    void failedExternalFinalizationLeavesOnlyTheFrozenCandidate() {
        Agent agent = finalAnswerAgent("candidate");
        DurableAgentDeployment deployment = deployment(agent, 1, context -> CompletableFuture.failedFuture(
                new IllegalStateException("verifier unavailable")));
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = stagedFinalCandidate(deployment, bridge);

        assertThatThrownBy(() -> bridge.invokeFinalization(frame, "finalization"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("verifier unavailable");
        assertThat(frame.finalizationCandidate()).isNotEmpty();
        assertThat(frame.finalizationDecision()).isEmpty();
        assertThat(frame.done()).isFalse();
    }

    @Test
    void recoveryPlanIsAClosedKernelValue() {
        EffectRecoveryPlan plan = EffectRecoveryPlan.reconcile(2, 5, Duration.ofSeconds(2), Duration.ofMinutes(10));

        assertThat(plan.mode()).isEqualTo(EffectRecoveryPlan.Mode.RECONCILE);
        assertThat(plan.maxAttempts()).isEqualTo(2);
        assertThat(plan.maxReconcileAttempts()).isEqualTo(5);
    }

    @Test
    void providerResponseLossCanReconcileWithoutRedispatch() {
        ScriptedModel model = new ScriptedModel("model");
        Agent agent = Agent.builder().id("agent").version("1").instructions("test").model(model).build();
        ContributionIdentity provider =
                ContributionIdentity.of("harness.agent-model:" + agent.id().value(), agent.version());
        EffectRecoveryPlan plan = EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(1), Duration.ofMinutes(5));
        AtomicInteger dispatches = new AtomicInteger();
        AtomicInteger reconciliations = new AtomicInteger();
        DurableModelBinding modelBinding = DurableModelBinding.reconcile(new ResolvedModel(provider, model),
                "a".repeat(64), plan,
                (request, context, attempt) -> {
                    dispatches.incrementAndGet();
                    return CompletableFuture.failedFuture(new IllegalStateException("simulated response loss"));
                },
                (request, context, attempt) -> {
                    reconciliations.incrementAndGet();
                    assertThat(attempt.effectId()).isEqualTo("provider-occurrence");
                    assertThat(attempt.effectId()).isNotBlank();
                    return new EffectReconcileOutcome.ConfirmedResult<>(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                    "recovered"), "recovered answer", List.of())));
                });
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(modelBinding), List.of(), hostPolicy());
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = DurableAgentProcess.initialFrame(deployment, request(),
                RunId.of("00000000-0000-0000-0000-000000000009"), NOW);
        frame = bridge.prepareStep(frame);
        frame = bridge.materializeStep(frame, "materialize");
        frame = bridge.admitStep(frame);

        assertThat(bridge.providerRecoveryPlan(frame)).isEqualTo(plan);
        EffectReconcileOutcome<DurableAgentFrame> outcome = bridge.reconcileProvider(frame, "provider-occurrence");
        DurableAgentFrame recovered = ((EffectReconcileOutcome.ConfirmedResult<DurableAgentFrame>) outcome).value();
        recovered = bridge.reduceProvider(recovered);

        assertThat(dispatches).hasValue(0);
        assertThat(reconciliations).hasValue(1);
        assertThat(recovered.done()).isTrue();
        assertThat(recovered.outcome().termination()).isEqualTo(RunTermination.COMPLETED);
    }

    @Test
    void deploymentCanRetainDifferentHistoricalProvidersForTheSameLogicalToolName() {
        Agent agent = agentWithoutResponse();
        Tool first = Tool
            .builder("lookup")
            .description("first provider")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("first"))
            .build();
        Tool second = Tool
            .builder("lookup")
            .description("second provider")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("second"))
            .build();
        ContributionIdentity firstProvider = ContributionIdentity.of("provider.first", "1");
        ContributionIdentity secondProvider = ContributionIdentity.of("provider.second", "1");
        DurableToolBinding firstBinding = DurableToolBinding.manual(new ResolvedTool(firstProvider, first), "1"
            .repeat(64), (invocation, attempt) -> ToolResult.success("first"));
        DurableToolBinding secondBinding = DurableToolBinding.manual(new ResolvedTool(secondProvider, second), "2"
            .repeat(64), (invocation, attempt) -> ToolResult.success("second"));

        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(firstBinding, secondBinding),
                hostPolicy());

        assertThat(deployment.requireTool(firstProvider, "lookup")).isSameAs(firstBinding);
        assertThat(deployment.requireTool(secondProvider, "lookup")).isSameAs(secondBinding);
    }

    @Test
    void deploymentDoesNotResolveDelimitedProviderIdentityAliases() {
        Agent agent = agentWithoutResponse();
        Tool tool = Tool.builder("lookup").description("Lookup").effect(EffectKind.READ_ONLY)
                .synchronous((invocation, context) -> ToolResult.success("first")).build();
        ContributionIdentity firstProvider = ContributionIdentity.of("a\nb", "c");
        ContributionIdentity absentProvider = ContributionIdentity.of("a", "b\nc");
        DurableToolBinding firstBinding = DurableToolBinding.manual(new ResolvedTool(firstProvider, tool),
                "1".repeat(64), (invocation, attempt) -> ToolResult.success("first"));
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(firstBinding), hostPolicy());

        assertThat(firstProvider).isNotEqualTo(absentProvider);
        assertThat(deployment.requireTool(firstProvider, "lookup")).isSameAs(firstBinding);
        assertThatThrownBy(() -> deployment.requireTool(absentProvider, "lookup"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void deploymentCanRetainDistinctToolProvidersContainingNewlines() {
        Agent agent = agentWithoutResponse();
        Tool tool = Tool.builder("lookup").description("Lookup").effect(EffectKind.READ_ONLY)
                .synchronous((invocation, context) -> ToolResult.success("unused")).build();
        ContributionIdentity firstProvider = ContributionIdentity.of("a\nb", "c");
        ContributionIdentity secondProvider = ContributionIdentity.of("a", "b\nc");
        DurableToolBinding firstBinding = DurableToolBinding.manual(new ResolvedTool(firstProvider, tool),
                "1".repeat(64), (invocation, attempt) -> ToolResult.success("first"));
        DurableToolBinding secondBinding = DurableToolBinding.manual(new ResolvedTool(secondProvider, tool),
                "2".repeat(64), (invocation, attempt) -> ToolResult.success("second"));
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))),
                List.of(firstBinding, secondBinding), hostPolicy());

        assertThat(deployment.requireTool(firstProvider, "lookup")).isSameAs(firstBinding);
        assertThat(deployment.requireTool(secondProvider, "lookup")).isSameAs(secondBinding);
    }

    @Test
    void deploymentCanRetainDistinctModelProvidersContainingNewlines() {
        Agent agent = agentWithoutResponse();
        ContributionIdentity firstProvider = ContributionIdentity.of("a\nb", "c");
        ContributionIdentity secondProvider = ContributionIdentity.of("a", "b\nc");
        DurableModelBinding firstBinding = DurableModelBinding.manual(
                new ResolvedModel(firstProvider, new ScriptedModel("first")), "1".repeat(64));
        DurableModelBinding secondBinding = DurableModelBinding.manual(
                new ResolvedModel(secondProvider, new ScriptedModel("second")), "2".repeat(64));
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64)), firstBinding, secondBinding),
                List.of(), hostPolicy());

        assertThat(deployment.requireModel(firstProvider)).isSameAs(firstBinding);
        assertThat(deployment.requireModel(secondProvider)).isSameAs(secondBinding);
    }

    @Test
    void hostPolicyConfigurationParticipatesInHistoricalBindingIdentity() {
        Agent agent = agentWithoutResponse();
        AgentHarness harness = AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();
        List<DurableModelBinding> models = List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64)));
        DurableAgentDeployment first = new DurableAgentDeployment(agent, harness, "0".repeat(64), models, List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        DurableAgentDeployment second = new DurableAgentDeployment(agent, harness, "0".repeat(64), models, List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "d".repeat(64)));

        assertThat(DurableAgentBindingIdentity.create(first).digest())
            .isNotEqualTo(DurableAgentBindingIdentity.create(second).digest());
    }

    @Test
    void durableSuccessfulWriteWithInvalidOutputPreservesOutcomeAndDoesNotRetry() {
        ToolCall call = new ToolCall(ToolCallId.of("durable-call"), "createOrder", "{}");
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("tool-response"), "", List.of(call))));
        Tool tool = Tool
            .builder("createOrder")
            .description("Create one order")
            .outputSchema("{\"type\":\"object\",\"required\":[\"id\"]}")
            .effect(EffectKind.WRITE)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        Agent agent = Agent
            .builder()
            .id("agent")
            .version("1")
            .instructions("Be useful")
            .model(model)
            .tool(tool)
            .build();
        AtomicInteger effects = new AtomicInteger();
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        DurableToolBinding toolBinding =
                DurableToolBinding.manual(new ResolvedTool(provider, tool), "b".repeat(64), (invocation, attempt) -> {
            effects.incrementAndGet();
            return ToolResult.successJson("{\"wrong\":true}");
        });
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(toolBinding), hostPolicy());
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = DurableAgentProcess.initialFrame(deployment, request(),
                RunId.of("00000000-0000-0000-0000-000000000006"), NOW);

        frame = bridge.prepareStep(frame);
        frame = bridge.materializeStep(frame, "materialize");
        frame = bridge.admitStep(frame);
        frame = bridge.invokeProvider(frame, "provider");
        frame = bridge.reduceProvider(frame);
        frame = bridge.prepareToolBatch(frame);
        frame = bridge.prepareTool(frame);
        frame = bridge.executeTool(frame, "tool-effect");

        ToolResult persisted = AgentObservationCodec.decodeToolResult(frame.currentToolResult());
        assertThat(effects).hasValue(1);
        assertThat(persisted.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(persisted.admission()).isEqualTo(ToolResult.ResultAdmission.REJECTED);
        assertThat(persisted.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(persisted.errorCode()).isEmpty();
        assertThat(persisted.admissionCode()).isEqualTo("TOOL_OUTPUT_INVALID");

        frame = bridge.acceptTool(frame);
        assertThat(frame.done()).isTrue();
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.TOOL_FAILURE);
        assertThat(frame.outcome().reasonCode()).isEqualTo("TOOL_OUTPUT_INVALID");
        assertThat(effects).hasValue(1);
    }

    @Test
    void completeBatchAdmissionRejectsBeforeAnyToolEffectIsIssued() {
        Tool first = Tool
            .builder("firstRead")
            .description("first")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        Tool denied = Tool
            .builder("deniedRead")
            .description("denied")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("batch"), "",
                    List.of(new ToolCall(ToolCallId.of("first"), "firstRead", "{}"),
                            new ToolCall(ToolCallId.of("denied"), "deniedRead", "{}")))));
        Agent agent =
                Agent
            .builder()
            .id("agent")
            .version("1")
            .instructions("test")
            .model(model)
            .tool(first)
            .tool(denied)
            .build();
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        AtomicInteger effects = new AtomicInteger();
        List<DurableToolBinding> bindings = List.of(DurableToolBinding.manual(new ResolvedTool(provider, first), "1"
                    .repeat(64), (call, attempt) -> {
                    effects.incrementAndGet();
                    return ToolResult.success("first");
                }),
                DurableToolBinding.manual(new ResolvedTool(provider, denied), "2".repeat(64), (call, attempt) -> {
                    effects.incrementAndGet();
                    return ToolResult.success("denied");
                }));
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), bindings,
                new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(
                                context.call().toolName().equals("deniedRead")
                                ? DurableToolAdmissionDecision.reject("admission.test-denied", "Denied by test")
                                : DurableToolAdmissionDecision.accept())), Optional.empty(), "c".repeat(64)));
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = toolBatchFrame(deployment, bridge, RunId.of("00000000-0000-0000-0000-000000000007"));

        frame = bridge.prepareToolBatch(frame);
        frame = bridge.admitToolBatch(frame, "admission-first");
        assertThat(frame.done()).isFalse();
        assertThat(frame.toolBatchAdmitted()).isFalse();
        frame = bridge.admitToolBatch(frame, "admission-denied");

        assertThat(frame.done()).isTrue();
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(effects).hasValue(0);
        assertThat(DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults()).messages())
            .filteredOn(message -> message.role() == MessageRole.TOOL)
            .extracting(message -> message.toolResult().orElseThrow().errorCode())
            .containsExactly("TOOL_BATCH_SKIPPED", "admission.test-denied");
    }

    @Test
    void approvalRequirementSuspendsWithoutHoldingAnEffectAndResumesTheExactCall() throws Exception {
        Tool write = Tool
            .builder("writeFile")
            .description("Write one exact workspace file")
            .effect(EffectKind.WRITE)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("batch"), "",
                    List.of(new ToolCall(ToolCallId.of("write-call"), "writeFile", "{\"path\":\"A.java\"}")))));
        Agent agent = Agent
            .builder()
            .id("agent")
            .version("1")
            .instructions("test")
            .model(model)
            .tool(write)
            .build();
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        AtomicInteger admissions = new AtomicInteger();
        AtomicInteger effects = new AtomicInteger();
        DurableToolBinding binding =
                DurableToolBinding.manual(new ResolvedTool(provider, write), "1".repeat(64), (call, attempt) -> {
            effects.incrementAndGet();
            return ToolResult.success("written");
        });
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                new DurableAgentHostPolicy(Optional.of(context -> {
                    admissions.incrementAndGet();
                    return CompletableFuture.completedFuture(DurableToolAdmissionDecision.requireApproval("workspace."
                            + "write-approval", "Workspace writes require approval", "workspace-write"));
                }), Optional.empty(), "c".repeat(64)));
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = toolBatchFrame(deployment, bridge, RunId.of("00000000-0000-0000-0000-000000000010"));

        frame = bridge.prepareToolBatch(frame);
        frame = bridge.admitToolBatch(frame, "admission");

        assertThat(frame.toolBatchAdmitted()).isFalse();
        assertThat(frame.toolApprovalRequest())
            .containsEntry("approvalPolicy", "workspace-write")
            .containsEntry("reasonCode", "workspace.write-approval")
            .containsEntry("effectKind", "WRITE")
            .containsEntry("deadline", NOW.plus(RunLimits.defaults().maxDuration()).toString());
        assertThat(AgentObservationCodec.map(frame.toolApprovalRequest().get("toolCall"), "toolApprovalRequest.toolCall"))
            .containsEntry("toolName", "writeFile")
            .containsEntry("input", "{\"path\":\"A.java\"}");
        var evidence = new TestEvidenceStore();
        var documents = new EvidenceDocuments(evidence);
        var continuation = new DurableAgentContinuation(frame.agentRunId(), documents.save(frame),
                DurableAgentContinuation.Route.APPROVAL, EffectRecoveryPlan.manual(),
                Map.of("approvalId", frame.toolApprovalRequest().get("approvalId").toString()));
        assertThat(new DurableAgentWaitDescriptionProvider()
            .describeWait(
                    new DurableWaitDescriptionContext("durable-agent",
                            "a".repeat(64), "toolApproval", Map.of("continuation", continuation), Map.of())))
            .isEqualTo(continuation.interaction());
        assertThat(new DurableAgentWaitDescriptionProvider(
                new DurableWaitDescriptionProvider() {
                    @Override
                    public Map<String, Object> describeWait(
                            DurableWaitDescriptionContext context) {
                        return Map.of("owner", "other");
                    }
                })
            .describeWait(
                    new DurableWaitDescriptionContext("other-process",
                            "a".repeat(64), "toolApproval", Map.of(), Map.of())))
            .isEqualTo(Map.of("owner", "other"));
        TbbpmModel process = TbbpmXmlParser
            .getInstance()
            .parse(FlowSource.of("durable-agent",
                    definitionContent().getBytes(StandardCharsets.UTF_8)));
        DurableValueSerializer serializer =
                new DurableValueSerializer(new DurableProcessCompiler()
            .lower(new TbbpmSemanticFrontend().compile(process)));
        ContinuationSnapshot roundTrip =
                serializer.decode(serializer.encode(ContinuationSnapshot.start(Map.of("continuation", continuation))));
        DurableAgentContinuation persistedContinuation =
                (DurableAgentContinuation) roundTrip.variables().get("continuation");
        DurableAgentFrame persisted = documents.read(persistedContinuation.frameRef(), DurableAgentFrame.class);
        assertThat(documents.save(persisted)).isEqualTo(continuation.frameRef());
        assertThat(bridge
            .applyToolApproval(persisted,DurableToolApprovalDecision.Outcome.APPROVED.name(),"operator-7","Reviewed serialized request",com.alibaba.compileflow.durable.api.wait.WaitOutcome.COMPLETED)
            .toolBatchAdmitted())
            .isTrue();
        assertThat(admissions).hasValue(1);
        assertThat(effects).hasValue(0);

        Map<String, Object> changedRequest = new LinkedHashMap<>(frame.toolApprovalRequest());
        changedRequest.put("approvalId", "approval_" + "f".repeat(48));
        DurableAgentFrame tampered = bridge.applyToolApproval(withApprovalRequest(frame, changedRequest),DurableToolApprovalDecision.Outcome.APPROVED.name(),"operator-7","Reviewed exact path",com.alibaba.compileflow.durable.api.wait.WaitOutcome.COMPLETED);
        assertThat(tampered.done()).isTrue();
        assertThat(tampered.outcome().termination()).isEqualTo(RunTermination.HOST_FAILURE);
        assertThat(tampered.outcome().reasonCode()).isEqualTo("tool-approval.invalid-request");
        assertThat(effects).hasValue(0);

        DurableAgentFrame rejected = bridge.applyToolApproval(frame,DurableToolApprovalDecision.Outcome.REJECTED.name(),"operator-8","Path was not allowed",com.alibaba.compileflow.durable.api.wait.WaitOutcome.COMPLETED);
        assertThat(rejected.done()).isTrue();
        assertThat(rejected.outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(rejected.outcome().reasonCode()).isEqualTo("approval.rejected");
        assertThat(effects).hasValue(0);

        frame = bridge.applyToolApproval(frame,DurableToolApprovalDecision.Outcome.APPROVED.name(),"operator-7","Reviewed exact path",com.alibaba.compileflow.durable.api.wait.WaitOutcome.COMPLETED);

        assertThat(frame.toolApprovalRequest()).isEmpty();
        assertThat(frame.toolBatchAdmitted()).isTrue();
        assertThat(admissions).hasValue(1);
        frame = bridge.prepareTool(frame);
        frame = bridge.executeTool(frame, "tool");
        assertThat(effects).hasValue(1);
    }

    @Test
    void invalidOnlyBatchDoesNotManufactureAnAdmissionEffect() {
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("batch"), "",
                    List.of(new ToolCall(ToolCallId.of("missing"), "missingTool", "{}")))));
        Agent agent = Agent.builder().id("agent").version("1").instructions("test").model(model).build();
        AtomicInteger admissions = new AtomicInteger();
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.of(context -> {
                    admissions.incrementAndGet();
                    return CompletableFuture.completedFuture(DurableToolAdmissionDecision.accept());
                }), Optional.empty(), "c".repeat(64)));
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = toolBatchFrame(deployment, bridge, RunId.of("00000000-0000-0000-0000-000000000009"));

        frame = bridge.prepareToolBatch(frame);

        assertThat(frame.toolBatchAdmitted()).isTrue();
        assertThat(admissions).hasValue(0);
    }

    @Test
    void failedWriteSkipsLaterWriteButAllowsReadOnlyDiagnosis() {
        Tool failedWrite = Tool
            .builder("failedWrite")
            .description("write")
            .effect(EffectKind.WRITE)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        Tool diagnosticRead = Tool
            .builder("diagnosticRead")
            .description("read")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        Tool dependentWrite = Tool
            .builder("dependentWrite")
            .description("write")
            .effect(EffectKind.WRITE)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("batch"), "",
                    List.of(new ToolCall(ToolCallId.of("failed"), "failedWrite", "{}"),
                            new ToolCall(ToolCallId.of("diagnose"), "diagnosticRead", "{}"),
                            new ToolCall(ToolCallId.of("dependent"), "dependentWrite", "{}")))));
        Agent agent = Agent
            .builder()
            .id("agent")
            .version("1")
            .instructions("test")
            .model(model)
            .tool(failedWrite)
            .tool(diagnosticRead)
            .tool(dependentWrite)
            .build();
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        AtomicInteger failedEffects = new AtomicInteger();
        AtomicInteger readEffects = new AtomicInteger();
        AtomicInteger dependentEffects = new AtomicInteger();
        List<DurableToolBinding> bindings = List.of(DurableToolBinding.manual(new ResolvedTool(provider, failedWrite),
                "1"
                    .repeat(64), (call, attempt) -> {
                    failedEffects.incrementAndGet();
                    return ToolResult.failure("WRITE_REJECTED", "write failed");
                }),
                DurableToolBinding.manual(new ResolvedTool(provider, diagnosticRead), "2".repeat(64), (call, attempt) -> {
                    readEffects.incrementAndGet();
                    return ToolResult.success("facts");
                }),
                DurableToolBinding.manual(new ResolvedTool(provider, dependentWrite), "3".repeat(64), (call, attempt) -> {
                    dependentEffects.incrementAndGet();
                    return ToolResult.success("must not execute");
                }));
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), bindings, hostPolicy());
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = toolBatchFrame(deployment, bridge, RunId.of("00000000-0000-0000-0000-000000000008"));
        assertThat(DurableStepEvidence.decode(frame.currentStep()).conversation()).isEmpty();
        frame = bridge.prepareToolBatch(frame);

        for (int index = 0; index < 3; index++) {
            frame = bridge.prepareTool(frame);
            if (frame.currentToolResult().isEmpty()) {
                frame = bridge.executeTool(frame, "tool-" + index);
            }
            frame = bridge.acceptTool(frame);
        }
        frame = bridge.completeToolBatch(frame);

        assertThat(failedEffects).hasValue(1);
        assertThat(readEffects).hasValue(1);
        assertThat(dependentEffects).hasValue(0);
        assertThat(DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults()).messages())
            .filteredOn(message -> message.role() == MessageRole.TOOL)
            .extracting(message -> message.toolResult().orElseThrow().errorCode())
            .containsExactly("WRITE_REJECTED", "", "TOOL_BATCH_SKIPPED_AFTER_WRITE_FAILURE");
    }

    @Test
    void invalidWriteArgumentsSkipLaterWriteButAllowReadOnlyDiagnosis() {
        assertPreflightBatch(EffectKind.WRITE, "TOOL_ARGUMENTS_INVALID", "TOOL_BATCH_SKIPPED_AFTER_WRITE_FAILURE", 0);
    }

    @Test
    void invalidReadArgumentsDoNotBlockLaterWrite() {
        assertPreflightBatch(EffectKind.READ_ONLY, "TOOL_ARGUMENTS_INVALID", "", 1);
    }

    @Test
    void unknownToolDoesNotInventWriteFailure() {
        assertPreflightBatch(null, "TOOL_NOT_FOUND", "", 1);
    }

    private static void assertPreflightBatch(EffectKind firstKind, String firstCode, String writeCode,
            int expectedWriteCalls) {
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger writeCalls = new AtomicInteger();
        AtomicInteger readCalls = new AtomicInteger();
        Tool first = firstKind == null ? null : Tool.builder("first")
                .description("Call with missing required arguments").effect(firstKind)
                .inputSchema("{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},\"required\":[\"value\"]}")
                .synchronous((invocation, context) -> ToolResult.success("unused")).build();
        Tool laterWrite = Tool.builder("laterWrite").description("Dependent write").effect(EffectKind.WRITE)
                .synchronous((invocation, context) -> ToolResult.success("unused")).build();
        Tool diagnosticRead = Tool.builder("diagnosticRead").description("Read-only diagnosis")
                .effect(EffectKind.READ_ONLY).synchronous((invocation, context) -> ToolResult.success("unused")).build();
        ScriptedModel model = new ScriptedModel("model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("preflight-batch"), "", List.of(
                        new ToolCall(ToolCallId.of("invalid-first"), "first", "{}"),
                        new ToolCall(ToolCallId.of("later-write"), "laterWrite", "{}"),
                        new ToolCall(ToolCallId.of("diagnostic-read"), "diagnosticRead", "{}")))));
        var agentBuilder = Agent.builder().id("agent").version("1").instructions("Run one tool batch").model(model)
                .tool(laterWrite).tool(diagnosticRead);
        if (first != null) {
            agentBuilder.tool(first);
        }
        Agent agent = agentBuilder.build();
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        List<DurableToolBinding> bindings = new ArrayList<>();
        if (first != null) {
            bindings.add(DurableToolBinding.manual(new ResolvedTool(provider, first), "1".repeat(64), (call, attempt) -> {
                firstCalls.incrementAndGet();
                return ToolResult.success("must not execute");
            }));
        }
        bindings.add(DurableToolBinding.manual(new ResolvedTool(provider, laterWrite), "2".repeat(64), (call, attempt) -> {
            writeCalls.incrementAndGet();
            return ToolResult.success("WRITE_SUCCESS");
        }));
        bindings.add(DurableToolBinding.manual(new ResolvedTool(provider, diagnosticRead), "3".repeat(64), (call, attempt) -> {
            readCalls.incrementAndGet();
            return ToolResult.success("READ_SUCCESS");
        }));
        DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), bindings, hostPolicy());
        DurableAgentActionBridge bridge = bridge(deployment);
        DurableAgentFrame frame = bridge.prepareToolBatch(toolBatchFrame(deployment, bridge,
                RunId.of("00000000-0000-0000-0000-000000000009")));
        for (int index = 0; index < 3; index++) {
            frame = bridge.prepareTool(frame);
            if (frame.currentToolResult().isEmpty()) {
                frame = bridge.executeTool(frame, "tool-" + index);
            }
            frame = bridge.acceptTool(frame);
        }
        frame = bridge.completeToolBatch(frame);
        assertThat(firstCalls).hasValue(0);
        assertThat(writeCalls).hasValue(expectedWriteCalls);
        assertThat(readCalls).hasValue(1);
        var state = DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults());
        assertThat(state.phase()).isEqualTo(AgentLoopState.Phase.READY_FOR_PROVIDER);
        List<AgentMessage> results = state.messages().stream().filter(message -> message.role() == MessageRole.TOOL).toList();
        assertThat(results).extracting(message -> message.inResponseTo().orElseThrow().value())
                .containsExactly("invalid-first", "later-write", "diagnostic-read");
        assertThat(results).extracting(message -> message.toolResult().orElseThrow().errorCode())
                .containsExactly(firstCode, writeCode, "");
        assertThat(results.get(0).toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(results.get(1).toolResult().orElseThrow().outcome()).isEqualTo(
                expectedWriteCalls == 0 ? ToolResult.Outcome.KNOWN_FAILURE : ToolResult.Outcome.SUCCEEDED);
        assertThat(results.get(2).toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(results.get(2).toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo("READ_SUCCESS");
        if (expectedWriteCalls != 0) {
            assertThat(results.get(1).toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo("WRITE_SUCCESS");
        }
    }

    @Test
    void durableBindingDistinguishesSameLogicalModelOnDifferentExecutionScopes() {
        var first = DurableAgentBindingIdentity.create(deployment(scopedAgent("a".repeat(64)), 1));
        var reconstructed = DurableAgentBindingIdentity.create(deployment(scopedAgent("a".repeat(64)), 2));
        var other = DurableAgentBindingIdentity.create(deployment(scopedAgent("b".repeat(64)), 1));
        assertThat(first.digest()).isEqualTo(reconstructed.digest()).isNotEqualTo(other.digest());
    }

    private static Agent scopedAgent(String scope) {
        var model = new io.github.ohyusu.longo.api.model.AgentModel() {
            public String id() { return "same-model"; }
            public Optional<String> executionScope() { return Optional.of(scope); }
            public io.github.ohyusu.longo.api.model.ModelCapabilities capabilities() {
                return io.github.ohyusu.longo.api.model.ModelCapabilities.toolCallingModel();
            }
            public CompletionStage<ModelResponse> generate(io.github.ohyusu.longo.api.model.ModelRequest request,
                    io.github.ohyusu.longo.api.model.ModelCallContext context,
                    java.util.function.Consumer<io.github.ohyusu.longo.api.model.ModelStreamEvent> events) {
                throw new AssertionError("Identity must not dispatch a model");
            }
        };
        return Agent.builder().id("agent").version("1").instructions("Be useful").model(model).build();
    }

    @Test
    void equivalentRuntimeGenerationCanResumeTheSameSemanticBinding() {
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
        Agent agent = Agent.builder().id("agent").version("1").instructions("Be useful").model(model).build();
        DurableAgentDeployment generationOne = deployment(agent, 1);
        DurableAgentDeployment generationTwo = deployment(agent, 2);
        DurableAgentBindingIdentity first = DurableAgentBindingIdentity.create(generationOne);
        DurableAgentBindingIdentity second = DurableAgentBindingIdentity.create(generationTwo);
        AgentRequest request = new AgentRequest(List.of(AgentMessage.user(MessageId.of("question"), "go")), Map.of());
        RunId runId = RunId.of("00000000-0000-0000-0000-000000000001");
        DurableAgentFrame frame = DurableAgentProcess.initialFrame(generationOne, request, runId, NOW);
        DurableAgentActionBridge firstGeneration = new DurableAgentActionBridge(digest -> digest
                    .value()
                    .equals(first.digest())
                ? Optional.of(generationOne)
                : Optional.empty(), Clock.fixed(NOW, ZoneOffset.UTC));
        DurableAgentActionBridge secondGeneration = new DurableAgentActionBridge(digest -> digest
                    .value()
                    .equals(second.digest())
                ? Optional.of(generationTwo)
                : Optional.empty(), Clock.fixed(NOW, ZoneOffset.UTC));

        frame = firstGeneration.prepareStep(frame);
        frame = firstGeneration.materializeStep(frame, "materialize");
        assertThat(DurableStepEvidence.decode(frame.currentStep()).runtimeGeneration()).isEqualTo(1);
        frame = secondGeneration.admitStep(frame);
        frame = secondGeneration.invokeProvider(frame, "provider");
        frame = secondGeneration.reduceProvider(frame);

        assertThat(first.digest()).isEqualTo(second.digest());
        assertThat(frame.done()).isTrue();
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.COMPLETED);
    }

    @Test
    void deadlineBetweenPreparationAndMaterializationStopsBeforeObservation() {
        DurableAgentDeployment deployment = deployment(agentWithoutResponse(), 1);
        DurableAgentBindingIdentity binding = DurableAgentBindingIdentity.create(deployment);
        DurableAgentDeploymentSource deployments =
                digest -> digest.value().equals(binding.digest()) ? Optional.of(deployment) : Optional.empty();
        DurableAgentFrame frame = DurableAgentProcess.initialFrame(deployment, request(),
                RunId.of("00000000-0000-0000-0000-000000000003"), NOW);
        frame = new DurableAgentActionBridge(deployments, Clock.fixed(NOW, ZoneOffset.UTC)).prepareStep(frame);

        frame = new DurableAgentActionBridge(deployments, Clock.fixed(Instant.parse(frame.deadline()), ZoneOffset.UTC))
            .materializeStep(frame, "materialize");

        assertThat(frame.done()).isTrue();
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.LIMIT_REACHED);
        assertThat(frame.currentStep()).isEmpty();
    }

    @Test
    void deadlineAfterAdmissionDoesNotDispatchTheProvider() {
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
        Agent agent = Agent.builder().id("agent").version("1").instructions("Be useful").model(model).build();
        DurableAgentDeployment deployment = deployment(agent, 1);
        DurableAgentBindingIdentity binding = DurableAgentBindingIdentity.create(deployment);
        DurableAgentDeploymentSource deployments =
                digest -> digest.value().equals(binding.digest()) ? Optional.of(deployment) : Optional.empty();
        DurableAgentActionBridge active = new DurableAgentActionBridge(deployments, Clock.fixed(NOW, ZoneOffset.UTC));
        DurableAgentFrame frame = DurableAgentProcess.initialFrame(deployment, request(),
                RunId.of("00000000-0000-0000-0000-000000000004"), NOW);
        frame = active.prepareStep(frame);
        frame = active.materializeStep(frame, "materialize");
        DurableAgentFrame admitted = active.admitStep(frame);
        DurableAgentActionBridge expired =
                new DurableAgentActionBridge(deployments, Clock.fixed(Instant.parse(admitted.deadline()), ZoneOffset.UTC));

        assertThatThrownBy(() -> expired.invokeProvider(admitted, "provider"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("deadline expired without a confirmed Effect receipt");
        assertThat(model.requests()).isEmpty();
        assertThat(admitted.done()).isFalse();
    }

    @Test
    void facadeUsesOneIdentityAndOneTerminalQuery() {
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
        Agent agent = Agent.builder().id("agent").version("1").instructions("Be useful").model(model).build();
        DurableAgentDeployment deployment = deployment(agent, 1);
        DurableAgentBindingIdentity binding = DurableAgentBindingIdentity.create(deployment);
        DurableAgentDeploymentSource deployments =
                digest -> digest.value().equals(binding.digest()) ? Optional.of(deployment) : Optional.empty();
        RecordingProcessService processes = new RecordingProcessService();
        var evidence = new TestEvidenceStore();
        DurableAgentService service =
                new DurableAgentService(processes, deployments, evidence, Clock.fixed(NOW, ZoneOffset.UTC));
        RunId runId = RunId.of("00000000-0000-0000-0000-000000000002");
        AgentRequest request = new AgentRequest(List.of(AgentMessage.user(MessageId.of("question"), "go")), Map.of());

        DurableAgentRun started = service.start(runId, deployment, request);

        assertThat(started.id()).isEqualTo(runId);
        assertThat(processes.runId.value()).isEqualTo(runId.value());
        assertThat(processes.definition).isEqualTo(DurableAgentProcess.DEFINITION);
        DurableToolApprovalDecision approval = DurableToolApprovalDecision.approve("operator-7", "Reviewed exact call");
        DurableAgentRun resumed = service.completeApproval(new WaitToken("opaque-wait-token"), approval);
        assertThat(resumed.id()).isEqualTo(runId);
        assertThat(processes.waitToken).isEqualTo(new WaitToken("opaque-wait-token"));
        assertThat(processes.waitResult).isEqualTo(approval.processVariables());
        assertThat(service.completeApproval(runId, new WaitToken("bound-approval"), approval).id()).isEqualTo(runId);
        var answer = new DurableQuestionAnswer("yes", "operator-7");
        assertThat(service.completeQuestion(runId, new WaitToken("bound-question"), answer).id()).isEqualTo(runId);
        assertThat(processes.waitResult).isEqualTo(answer.processVariables());
        var actions = new DurableAgentProcessActions(deployments, evidence,
                Clock.fixed(NOW, ZoneOffset.UTC));
        var continuation = (DurableAgentContinuation) processes.input.get("continuation");
        continuation = actions.materialize(continuation, "materialize");
        continuation = actions.provider(continuation, "provider");
        processes.result = new ProcessRunResult.Succeeded(processes.runId, ProcessRef.DEFAULT_NAMESPACE,
                processes.definition.code(), null, Map.of("result", continuation), NOW.plusSeconds(1));

        DurableAgentResult result = service.result(runId);

        assertThat(result).isInstanceOf(DurableAgentResult.Completed.class);
        DurableAgentResult.Completed completed = (DurableAgentResult.Completed) result;
        assertThat(completed.result().text()).isEqualTo("done");
        assertThat(completed.result().startedAt()).isEqualTo(NOW);
        assertThat(completed.result().finishedAt()).isEqualTo(NOW.plusSeconds(1));
    }

    private static DurableAgentDeployment deployment(Agent agent, long generation) {
        return new DurableAgentDeployment(agent,
                AgentHarness.builder().runtimeGeneration(generation).clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(),
                "0".repeat(64), List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                hostPolicy());
    }

    private static DurableAgentDeployment deployment(Agent agent, long generation, FinalizationGate finalizationGate) {
        return new DurableAgentDeployment(agent,
                AgentHarness.builder().runtimeGeneration(generation).clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(),
                "0".repeat(64), List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.of(finalizationGate), "c".repeat(64)));
    }

    private static DurableAgentHostPolicy hostPolicy() {
        return new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64));
    }

    private static DurableAgentActionBridge bridge(DurableAgentDeployment deployment) {
        String binding = DurableAgentBindingIdentity.create(deployment).digest();
        return new DurableAgentActionBridge(digest -> digest.value().equals(binding)
                ? Optional.of(deployment)
                : Optional.empty(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static DurableAgentFrame stagedFinalCandidate(DurableAgentDeployment deployment,
            DurableAgentActionBridge bridge) {
        DurableAgentFrame frame = DurableAgentProcess.initialFrame(deployment, request(),
                RunId.of("00000000-0000-0000-0000-000000000005"), NOW);
        frame = bridge.prepareStep(frame);
        frame = bridge.materializeStep(frame, "materialize");
        frame = bridge.admitStep(frame);
        frame = bridge.invokeProvider(frame, "provider");
        return bridge.reduceProvider(frame);
    }

    private static DurableAgentFrame toolBatchFrame(DurableAgentDeployment deployment, DurableAgentActionBridge bridge,
            RunId runId) {
        DurableAgentFrame frame = DurableAgentProcess.initialFrame(deployment, request(), runId, NOW);
        frame = bridge.prepareStep(frame);
        frame = bridge.materializeStep(frame, "materialize");
        frame = bridge.admitStep(frame);
        frame = bridge.invokeProvider(frame, "provider");
        return bridge.reduceProvider(frame);
    }

    private static DurableAgentFrame withApprovalRequest(DurableAgentFrame frame, Map<String, Object> request) {
        return new DurableAgentFrame(frame.schemaVersion(), frame.bindingDigest(), frame.agentState(),
                frame.agentRunId(), frame.deadline(), frame.runLimits(), frame.requestContext(), frame.currentStep(),
                frame.providerResponse(), frame.finalizationCandidate(), frame.finalizationDecision(),
                frame.toolBatchTruncated(), frame.toolBatchAdmitted(), frame.toolAdmissionIndex(), request,
                frame.toolIndex(), frame.currentToolCall(), frame.currentToolResult(), frame.stagedToolMessages(),
                frame.outcome(), frame.invocationHistory(), frame.acceptedAt(), frame.interactions());
    }

    private static Agent finalAnswerAgent(String answer) {
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), answer, List.of())));
        return Agent.builder().id("agent").version("1").instructions("Be useful").model(model).build();
    }

    private static Agent agentWithoutResponse() {
        return Agent
            .builder()
            .id("agent")
            .version("1")
            .instructions("Be useful")
            .model(new ScriptedModel("model"))
            .build();
    }

    private static AgentRequest request() {
        return new AgentRequest(List.of(AgentMessage.user(MessageId.of("question"), "go")), Map.of());
    }

    private static String definitionContent() {
        try (InputStream input = DurableAgentProcessTest.class
            .getClassLoader()
            .getResourceAsStream(DurableAgentProcess.DEFINITION.resourcePath())) {
            if (input == null) {
                throw new AssertionError("Bundled Durable Agent definition is missing");
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new AssertionError("Bundled Durable Agent definition cannot be read", failure);
        }
    }

    private static final class RecordingProcessService implements DurableProcessEngine {
        @Override
        public void startWorkers() {}

        @Override
        public void stopWorkers() {}

        @Override
        public CompletionStage<Void> stopWorkersAsync() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public DurableOperatorService operator() {
            throw new UnsupportedOperationException("Not used by this recording engine");
        }

        @Override
        public DurableProcessTooling tooling() {
            throw new UnsupportedOperationException("Not used by this recording engine");
        }

        @Override
        public WorkerState workerState() {
            return WorkerState.DISABLED;
        }

        @Override
        public void close() {}

        private ProcessRunId runId;
        private ProcessDefinition.Classpath definition;
        private Map<String, ?> input;
        private ProcessRunResult result;
        private WaitToken waitToken;
        private Map<String, ?> waitResult;

        @Override
        public ProcessRun start(ProcessRunId runId, ProcessDefinition definition, Map<String, ?> input) {
            assertThat(definition).isEqualTo(DurableAgentProcess.DEFINITION);
            this.runId = runId;
            this.definition = (ProcessDefinition.Classpath) definition;
            this.input = Map.copyOf(input);
            this.result = new ProcessRunResult.NotCompleted(runId, ProcessRef.DEFAULT_NAMESPACE, definition.code(), null,
                    ProcessRunStatus.RUNNABLE);
            return view(ProcessRunStatus.RUNNABLE, null);
        }

        @Override
        public ProcessRun start(ProcessRunId runId, ProcessRef process, Map<String, ?> input) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ProcessRun start(ProcessRunId runId, ProcessRef.Alias process, Map<String, ?> input,
                AliasRoutingOptions options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ProcessRun completeWait(WaitToken waitToken, Map<String, ?> result) {
            this.waitToken = waitToken;
            this.waitResult = Map.copyOf(result);
            return view(ProcessRunStatus.RUNNABLE, null);
        }

        @Override
        public ProcessRun completeWait(ProcessRunId expectedRunId, WaitToken waitToken, Map<String, ?> result) {
            assertThat(expectedRunId).isEqualTo(runId);
            return completeWait(waitToken, result);
        }

        @Override
        public ProcessRun cancel(ProcessRunId runId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ProcessRun> getRun(ProcessRunId runId) {
            throw new AssertionError("Terminal result projection must use one authoritative query");
        }

        @Override
        public ProcessRunPage listRuns(ProcessRunQuery query) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ProcessRunResult getRunResult(ProcessRunId runId) {
            return result == null || !runId.equals(this.runId) ? new ProcessRunResult.NotFound(runId) : result;
        }

        private ProcessRun view(ProcessRunStatus status, Instant completedAt) {
            return new ProcessRun(runId, ProcessRef.DEFAULT_NAMESPACE, definition.code(), null, status,
                    new ProcessRunControl(ProcessRunControlState.ACTIVE, 0), ActiveWorkSummary.NONE, NOW, null, null,
                    null, null, NOW, completedAt == null ? NOW : completedAt, completedAt);
        }
    }
}
