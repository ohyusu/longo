package io.github.ohyusu.longo.governance.manifest;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.governance.attestation.StepAttestor;
import io.github.ohyusu.longo.governance.attestation.StepAttestationContext;
import io.github.ohyusu.longo.governance.attestation.StepAttestationAdmissionGate;
import io.github.ohyusu.longo.governance.attestation.FileStepAttestor;
import io.github.ohyusu.longo.governance.attestation.GovernanceSnapshotRecorder;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.governance.policy.ToolPolicyAdmissionGate;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgentRunner;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.testkit.DeterministicExecutionIdGenerator;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GovernanceContractTest {
    private static final Instant NOW = Instant.parse("2026-08-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void exactGrantChangesCannotReuseAnAttestedStepIdentity() {
        Agent definition = simpleDefinition("agent", "instructions");
        var recorder =
                new GovernanceSnapshotRecorder(ApplicationManifest.create("app", "1.0.0", List.of(definition), NOW));
        var context = HarnessStepContext
            .builder(definition.id(), RunId.of("run"), TurnId.of("turn"), NOW.plusSeconds(60))
            .conversation(List.of(AgentMessage.system(MessageId.of("system"), definition.instructions()),
                    AgentMessage.user(MessageId.of("input"), "hello")))
            .build();
        var snapshot = AgentHarness
            .builder()
            .clock(CLOCK)
            .build()
            .materializeStep(definition, context)
            .toCompletableFuture()
            .join();
        var first = new StepAttestationContext(RunId.of("run"), TurnId.of("turn"), definition.id(), definition.version(),
                AgentDefinitionDigests.agent(definition), snapshot,
                RunLimits.defaults(), Set.of("cap:" + (char) 0xD800), NOW);
        var changed = new StepAttestationContext(RunId.of("run"), TurnId.of("turn"), definition.id(),
                definition.version(), AgentDefinitionDigests.agent(definition), snapshot,
                RunLimits.defaults(), Set.of("cap:" + (char) 0xD801), NOW);
        var original = recorder.attestStep(first).toCompletableFuture().join();
        assertThat(recorder.attestStep(first).toCompletableFuture().join().digest()).isEqualTo(original.digest());
        assertThat(first.grantedCapabilities()).doesNotContain("cap:" + (char) 0xD801);
        assertThatThrownBy(() -> recorder.attestStep(changed).toCompletableFuture().join())
            .hasMessageContaining("different semantic input");
    }

    @Test
    void manifestDigestIsCanonicalAcrossDefinitionOrder() {
        Agent first = simpleDefinition("a", "one");
        Agent second = simpleDefinition("b", "two");

        ApplicationManifest left = ApplicationManifest.create("app", "1.0.0", List.of(first, second), NOW);
        ApplicationManifest right =
                ApplicationManifest.create("app", "1.0.0", List.of(second, first), NOW.plusSeconds(60));

        assertThat(left.digest()).isEqualTo(right.digest());
        assertThat(left.agents())
            .extracting(agent -> agent.agentId().value())
            .containsExactly("a", "b");
    }

    @Test
    void executableContractDriftIsRejectedBeforeRunStarts() {
        Agent admitted = simpleDefinition("agent", "admitted");
        ApplicationManifest manifest = ApplicationManifest.create("app", "1.0.0", List.of(admitted), NOW);
        Agent drifted = simpleDefinition("agent", "drifted");

        assertThatThrownBy(() -> requireAdmitted(manifest, drifted))
            .isInstanceOf(ManifestViolationException.class)
            .satisfies(failure -> assertThat(((ManifestViolationException) failure).verification().problems())
                .extracting(ManifestProblem::code)
                .contains("manifest.instructions-mismatch", "manifest.contract-mismatch"));
    }

    @Test
    void missingCapabilityFailsClosedBeforeToolExecution() {
        ToolCall call = new ToolCall(ToolCallId.of("call_1"), "createCampaign", "{}");
        ScriptedModel model = new ScriptedModel("model").enqueue(toolResponse(call));
        AtomicInteger executions = new AtomicInteger();
        Tool tool = Tool
            .builder("createCampaign")
            .description("Create campaign")
            .effect(EffectKind.WRITE)
            .handler((invocation, context) -> {
                executions.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.success("created"));
            })
            .build();
        Agent definition = Agent
            .builder()
            .id("campaign-agent")
            .version("1.0.0")
            .instructions("Create safe campaigns")
            .model(model)
            .tool(tool)
            .build();
        ApplicationManifest manifest = ApplicationManifest.create("app", "1.0.0", List.of(definition), NOW);
        AgentRunnerOptions governed = options()
            .toBuilder()
            .toolAdmissionGate(
                    new ToolPolicyAdmissionGate(context -> CompletableFuture.completedFuture(PolicyDecision.deny("cap"
                                    + "ability.missing", "campaign.create is required")),
                            request -> CompletableFuture.failedFuture(
                                    new AssertionError("approval must not be requested")), Set.of(), CLOCK))
            .build();

        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(manifest);
        AgentHarness harness = governedHarness(recorder);
        try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, governed)) {
            requireAdmitted(manifest, definition);
            AgentResult result = runner.run(definition, AgentRequest.text("create"));

            assertThat(result.termination()).isEqualTo(RunTermination.REJECTED);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("capability.missing");
            assertThat(executions).hasValue(0);
        }
    }

    @Test
    void commitsOneExactStepIdentityBeforeModelDispatch() {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create("app", "1.0.0", List.of(definition), NOW);

        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(manifest);
        AgentHarness harness = governedHarness(recorder);
        try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, options())) {
            requireAdmitted(manifest, definition);
            AgentRunHandle handle = runner.start(definition, AgentRequest.text("hello"));
            AgentResult result = handle.await();
            TurnId turnId = TurnId.of(handle.id().value() + "_turn_1");

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(recorder.stepAttestation(handle.id(), turnId)).hasValueSatisfying(attestation -> {
                assertThat(attestation.kind()).isEqualTo("compileflow.step-attestation.v1");
                assertThat(attestation.metadata()).containsKeys("agentContractDigest", "harnessStepDigest",
                        "runtimeGeneration");
            });
        }
    }

    @Test
    void persistentAttestationIsOneRedactedRecordPerProviderStep(@TempDir Path temporaryDirectory) throws Exception {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create("app", "1.0.0", List.of(definition), NOW);
        Path auditFile = temporaryDirectory.resolve("governance.cfaudit");

        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(manifest);
        try (FileStepAttestor attestor = new FileStepAttestor(auditFile, recorder)) {
            AgentHarness harness = governedHarness(attestor);
            try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, options())) {
                requireAdmitted(manifest, definition);
                assertThat(runner.run(definition, AgentRequest.text("private customer input")).termination())
                    .isEqualTo(RunTermination.COMPLETED);
            }
        }

        String audit = Files.readString(auditFile);
        assertThat(audit.lines()).hasSize(2);
        assertThat(audit).doesNotContain("private customer input");
        try (FileStepAttestor reopened = new FileStepAttestor(auditFile, manifest)) {
            assertThat(reopened.recordCount()).isEqualTo(1);
        }
    }

    @Test
    void oneCanonicalContractCoversProviderOptionsAndToolOutputSchema() {
        Tool inputOnly = Tool
            .builder("lookup")
            .description("Lookup")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        Tool structured = Tool
            .builder("lookup")
            .description("Lookup")
            .outputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        Agent first = Agent
            .builder()
            .id("agent")
            .version("1.0.0")
            .instructions("instructions")
            .model(new ScriptedModel("model"))
            .modelOptions(Map.of("temperature", 0.1))
            .tool(inputOnly)
            .build();
        Agent second = Agent
            .builder()
            .id("agent")
            .version("1.0.0")
            .instructions("instructions")
            .model(new ScriptedModel("model"))
            .modelOptions(Map.of("temperature", 0.2))
            .tool(structured)
            .build();

        assertThat(ManifestAgent.from(first).contractDigest()).isEqualTo(AgentDefinitionDigests.agent(first));
        assertThat(ManifestAgent.from(first).contractDigest()).isNotEqualTo(ManifestAgent
            .from(second)
            .contractDigest());
        assertThat(AgentDefinitionDigests.tool(inputOnly)).isNotEqualTo(AgentDefinitionDigests.tool(structured));
    }

    @Test
    void agentAnnotationsDoNotChangeTheSemanticContract() {
        Agent first = Agent
            .builder()
            .id("agent")
            .version("1.0.0")
            .instructions("instructions")
            .model(new ScriptedModel("model"))
            .metadata(Map.of("product", "first"))
            .build();
        Agent second = Agent
            .builder()
            .id("agent")
            .version("1.0.0")
            .instructions("instructions")
            .model(new ScriptedModel("model"))
            .metadata(Map.of("product", "second"))
            .build();

        assertThat(ManifestAgent.from(first).contractDigest()).isEqualTo(ManifestAgent.from(second).contractDigest());
    }

    @Test
    void sameTurnIdInDifferentRunsHasIndependentStepAuthority() {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create("app", "1.0.0", List.of(definition), NOW);
        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(manifest);
        RunId firstRun = RunId.of("run_A");
        RunId secondRun = RunId.of("run_B");
        TurnId sharedTurn = TurnId.of("turn_1");

        recorder.attestStep(stepContext(definition, firstRun, sharedTurn)).toCompletableFuture().join();
        recorder.attestStep(stepContext(definition, secondRun, sharedTurn)).toCompletableFuture().join();

        assertThat(recorder.stepAttestation(firstRun, sharedTurn)).isPresent();
        assertThat(recorder.stepAttestation(secondRun, sharedTurn)).isPresent();
    }

    @Test
    void inMemoryRecorderFailsClosedAtConfiguredRunCapacity() {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create("app", "1.0.0", List.of(definition), NOW);
        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(manifest, 1, 2);

        StepAttestationContext first = stepContext(definition, RunId.of("run_1"), TurnId.of("turn_1"));
        recorder.attestStep(first).toCompletableFuture().join();

        assertThatThrownBy(() -> recorder
            .attestStep(stepContext(definition, RunId.of("run_2"), TurnId.of("turn_2")))
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(IllegalStateException.class)
            .hasMessageContaining("capacity");
        assertThat(recorder.stepAttestation(RunId.of("run_1"), TurnId.of("turn_1"))).isPresent();
        assertThat(recorder.stepAttestation(RunId.of("run_2"), TurnId.of("turn_2"))).isEmpty();
    }

    private static StepAttestationContext stepContext(Agent agent, RunId runId, TurnId turnId) {
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of(agent.id().value()), runId, turnId, NOW.plusSeconds(60))
            .conversation(List.of(AgentMessage.system(MessageId.of("system_" + turnId.value()), agent.instructions()),
                    AgentMessage.user(MessageId.of("request_" + turnId.value()), "request")))
            .build();
        HarnessStepSnapshot snapshot;
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).build();
        {
            snapshot = harness.materializeStep(agent, context).toCompletableFuture().join();
        }
        return new StepAttestationContext(runId, turnId, agent.id(), agent.version(),
                AgentDefinitionDigests.agent(agent), snapshot, context.runLimits(), Set.of(), NOW);
    }

    private static AgentRunnerOptions options() {
        return AgentRunnerOptions
            .builder()
            .clock(CLOCK)
            .idGenerator(new DeterministicExecutionIdGenerator())
            .build();
    }

    private static AgentHarness governedHarness(StepAttestor attestor) {
        return AgentHarness
            .builder()
            .clock(CLOCK)
            .stepAdmissionGate(
                    new StepAttestationAdmissionGate(attestor, Set.of(), CLOCK,
                            ContributionIdentity.of("test-attestation", "1")))
            .build();
    }

    private static void requireAdmitted(ApplicationManifest manifest, Agent agent) {
        ManifestVerification verification = ManifestVerifier.verify(manifest, agent);
        if (!verification.valid()) {
            throw new ManifestViolationException(verification);
        }
    }

    private static Agent simpleDefinition(String id, String instructions) {
        ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("response_" + id), "done", List.of())));
        return Agent.builder().id(id).version("1.0.0").instructions(instructions).model(model).build();
    }

    private static ModelResponse toolResponse(ToolCall call) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("model_tool"), "", List.of(call)),
                Optional.of("provider_1"), ModelResponseStatus.COMPLETE, "tool_calls",
                ModelUsage.zero(), Map.of());
    }
}
