package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.attestation.RunAttestationContext;
import com.alibaba.compileflow.agent.api.context.ContextItem;
import com.alibaba.compileflow.agent.api.context.ContextSource;
import com.alibaba.compileflow.agent.api.context.ContextSourceContext;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.event.AgentEventCodes;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.guardrail.GuardrailDecision;
import com.alibaba.compileflow.agent.api.guardrail.InputGuardrail;
import com.alibaba.compileflow.agent.api.guardrail.InputGuardrailContext;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.JsonOutputSchema;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.api.runtime.AgentRunHandle;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;
import com.alibaba.compileflow.agent.core.LocalAgentRunnerOptions;
import com.alibaba.compileflow.agent.testkit.DeterministicIdGenerator;
import com.alibaba.compileflow.agent.testkit.EventProbe;
import com.alibaba.compileflow.agent.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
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

    @Test
    void manifestDigestIsCanonicalAcrossDefinitionOrder() {
        Agent first = simpleDefinition("a", "one");
        Agent second = simpleDefinition("b", "two");

        ApplicationManifest left = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(first, second), NOW);
        ApplicationManifest right = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(second, first), NOW.plusSeconds(60));

        assertThat(left.digest()).isEqualTo(right.digest());
        assertThat(left.agents())
                .extracting(agent -> agent.agentId().value())
                .containsExactly("a", "b");
    }

    @Test
    void executableInstructionDriftIsRejectedBeforeRunStarts() {
        Agent admitted = simpleDefinition("agent", "admitted");
        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(admitted), NOW);
        Agent drifted = simpleDefinition("agent", "drifted");

        try (GovernedAgentRunner runner = new GovernedAgentRunner(
                manifest, options(Set.of()))) {
            assertThatThrownBy(() -> runner.start(
                    drifted, AgentRequest.text("hello")))
                    .isInstanceOf(ManifestViolationException.class)
                    .satisfies(failure -> assertThat(
                            ((ManifestViolationException) failure)
                                    .verification().problems())
                            .extracting(ManifestProblem::code)
                            .contains(
                                    "manifest.instructions-mismatch",
                                    "manifest.contract-mismatch"));
        }
    }

    @Test
    void missingCapabilityFailsClosedBeforeBindingExecution() {
        ToolCall call = new ToolCall(
                ToolCallId.of("call_1"), "createCampaign", "{}");
        ScriptedModel model = new ScriptedModel("model")
                .enqueue(toolResponse(call));
        AtomicInteger executions = new AtomicInteger();
        ToolSpec spec = new ToolSpec(
                "createCampaign",
                "Create campaign",
                "{\"type\":\"object\"}",
                Effects.idempotentWrite("businessKey"),
                Set.of("campaign.create"),
                Map.of());
        Tool tool = new Tool(spec, (invocation, context) -> {
            executions.incrementAndGet();
            return CompletableFuture.completedFuture(
                    ToolResult.success("created"));
        });
        Agent definition = Agent.builder()
                .id("campaign-agent")
                .version("1.0.0")
                .instructions("Create safe campaigns")
                .model(model)
                .tool(tool)
                .build();
        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);

        try (GovernedAgentRunner runner = new GovernedAgentRunner(
                manifest, options(Set.of()))) {
            AgentResult result = runner.run(
                    definition, AgentRequest.text("create"));

            assertThat(result.termination())
                    .isEqualTo(RunTermination.POLICY_DENIED);
            assertThat(result.metadata().get("reasonCode"))
                    .isEqualTo("capability.missing");
            assertThat(executions).hasValue(0);
        }
    }

    @Test
    void runAndTurnSnapshotsChangeWhenSemanticInputChanges() {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);
        RunSnapshot runSnapshot = RunSnapshot.capture(
                RunId.of("run_1"), manifest, definition,
                Set.of("orders.read"), NOW);
        ModelRequest firstRequest = new ModelRequest(
                List.of(AgentMessage.user(
                        MessageId.of("m1"), "first")),
                List.of(new ModelTool(
                        "lookup", "Lookup", "{\"type\":\"object\"}", Map.of())),
                Map.of("temperature", 0.1));
        ModelRequest secondRequest = new ModelRequest(
                List.of(AgentMessage.user(
                        MessageId.of("m1"), "changed")),
                firstRequest.tools(),
                firstRequest.options());

        TurnSnapshot first = TurnSnapshot.capture(
                TurnId.of("turn_1"), runSnapshot, "model",
                firstRequest, List.of("session"), NOW);
        TurnSnapshot second = TurnSnapshot.capture(
                TurnId.of("turn_1"), runSnapshot, "model",
                secondRequest, List.of("session"), NOW);

        assertThat(first.digest()).isNotEqualTo(second.digest());
        assertThat(first.messagesDigest()).isNotEqualTo(second.messagesDigest());
    }

    @Test
    void governedRuntimeRequiresExactExtensionArtifactBinding() {
        Agent definition = simpleDefinition("agent", "instructions");
        ContextSource source = governedSource("a".repeat(64));
        LocalAgentRunnerOptions options = LocalAgentRunnerOptions.builder()
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .idGenerator(new DeterministicIdGenerator())
                .contextSource(source)
                .build();
        ApplicationManifest missing = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);

        assertThatThrownBy(() -> new GovernedAgentRunner(missing, options))
                .isInstanceOf(ManifestViolationException.class)
                .satisfies(failure -> assertThat(
                        ((ManifestViolationException) failure)
                                .verification().problems())
                        .extracting(ManifestProblem::code)
                        .containsExactly("manifest.extension-not-admitted"));

        ManifestComponent component = ManifestComponent.from(
                source, ManifestComponentKind.CONTEXT_SOURCE);
        ApplicationManifest admitted = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), List.of(component), NOW);
        try (GovernedAgentRunner runner = new GovernedAgentRunner(
                admitted, options)) {
            AgentResult result = runner.run(
                    definition, AgentRequest.text("hello"));
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
        }
    }

    @Test
    void governedGuardrailMustBeArtifactBoundInTheManifest() {
        Agent definition = simpleDefinition("agent", "instructions");
        InputGuardrail guardrail = governedInputGuardrail("b".repeat(64));
        LocalAgentRunnerOptions options = LocalAgentRunnerOptions.builder()
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .idGenerator(new DeterministicIdGenerator())
                .inputGuardrail(guardrail)
                .build();
        ApplicationManifest missing = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);

        assertThatThrownBy(() -> new GovernedAgentRunner(missing, options))
                .isInstanceOf(ManifestViolationException.class)
                .satisfies(failure -> assertThat(
                        ((ManifestViolationException) failure)
                                .verification().problems())
                        .extracting(ManifestProblem::code)
                        .containsExactly("manifest.extension-not-admitted"));

        ManifestComponent component = ManifestComponent.from(
                guardrail, ManifestComponentKind.INPUT_GUARDRAIL);
        ApplicationManifest admitted = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), List.of(component), NOW);
        try (GovernedAgentRunner runner = new GovernedAgentRunner(
                admitted, options)) {
            AgentResult result = runner.run(
                    definition, AgentRequest.text("hello"));
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            RunSnapshot snapshot = runner.snapshotRecorder()
                    .runSnapshot(result.runId())
                    .orElseThrow();
            assertThat(snapshot.enabledComponentDigests()).hasSize(1);
        }
    }

    @Test
    void commitsRunAndEffectiveTurnSnapshotsBeforeModelDispatch() {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);

        try (GovernedAgentRunner runner = new GovernedAgentRunner(
                manifest, options(Set.of("orders.read")))) {
            AgentRunHandle handle = runner.start(
                    definition, AgentRequest.text("hello"));
            EventProbe events = new EventProbe();
            handle.events().subscribe(events);
            AgentResult result = handle.await();
            events.await(Duration.ofSeconds(1));

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            RunSnapshot run = runner.snapshotRecorder()
                    .runSnapshot(handle.id()).orElseThrow();
            TurnId turnId = events.events().stream()
                    .filter(event -> event.code().equals(
                            AgentEventCodes.TURN_SNAPSHOT_COMMITTED))
                    .findFirst()
                    .flatMap(event -> event.turnId())
                    .orElseThrow();
            TurnSnapshot turn = runner.snapshotRecorder()
                    .turnSnapshot(turnId).orElseThrow();
            assertThat(turn.runSnapshotDigest()).isEqualTo(run.digest());
            assertThat(turn.messagesDigest()).matches("[0-9a-f]{64}");
            assertThat(events.codes()).containsSubsequence(
                    AgentEventCodes.RUN_STARTED,
                    AgentEventCodes.RUN_SNAPSHOT_COMMITTED,
                    AgentEventCodes.TURN_PREPARED,
                    AgentEventCodes.TURN_SNAPSHOT_COMMITTED,
                    AgentEventCodes.MODEL_STARTED,
                    AgentEventCodes.MODEL_RESPONSE_ACCEPTED,
                    AgentEventCodes.RUN_COMPLETED);
        }
    }

    @Test
    void persistentGovernedRunnerCommitsRedactedAuditBeforeModelDispatch(
            @TempDir Path temporaryDirectory) throws Exception {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);
        Path auditFile = temporaryDirectory.resolve("governance.cfaudit");

        try (GovernedAgentRunner runner = GovernedAgentRunner.persistent(
                manifest, options(Set.of("orders.read")), auditFile)) {
            AgentResult result = runner.run(
                    definition, AgentRequest.text("private customer input"));

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
        }

        String audit = Files.readString(auditFile);
        assertThat(audit.lines()).hasSize(3);
        assertThat(audit).doesNotContain("private customer input");
        try (FileRuntimeAttestor reopened = new FileRuntimeAttestor(
                auditFile,
                new GovernanceSnapshotRecorder(
                        manifest, List.of(), List.of()))) {
            assertThat(reopened.recordCount()).isEqualTo(2);
        }
    }

    @Test
    void structuredOutputContractParticipatesInRunAndTurnIdentity() {
        JsonOutputSchema firstSchema = JsonOutputSchema.of(
                "answer",
                "{\"type\":\"object\",\"required\":[\"answer\"]}");
        JsonOutputSchema secondSchema = JsonOutputSchema.of(
                "answer",
                "{\"type\":\"object\",\"required\":[\"value\"]}");
        ScriptedModel firstModel = new ScriptedModel(
                "model",
                new com.alibaba.compileflow.agent.api.model.ModelCapabilities(
                        false, true));
        ScriptedModel secondModel = new ScriptedModel(
                "model",
                new com.alibaba.compileflow.agent.api.model.ModelCapabilities(
                        false, true));
        Agent firstAgent = Agent.builder()
                .id("structured-agent")
                .version("1.0.0")
                .instructions("Return JSON")
                .model(firstModel)
                .outputSchema(firstSchema)
                .build();
        Agent secondAgent = Agent.builder()
                .id("structured-agent")
                .version("1.0.0")
                .instructions("Return JSON")
                .model(secondModel)
                .outputSchema(secondSchema)
                .build();

        ManifestAgent firstManifest = ManifestAgent.from(firstAgent);
        ManifestAgent secondManifest = ManifestAgent.from(secondAgent);
        assertThat(firstManifest.outputSchemaDigest()).isPresent();
        assertThat(firstManifest.contractDigest())
                .isNotEqualTo(secondManifest.contractDigest());

        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(firstAgent), NOW);
        RunSnapshot run = RunSnapshot.capture(
                RunId.of("run_1"), manifest, firstAgent, Set.of(), NOW);
        ModelRequest firstRequest = new ModelRequest(
                List.of(AgentMessage.user(MessageId.of("m1"), "answer")),
                List.of(), Map.of(), Optional.of(firstSchema));
        ModelRequest secondRequest = new ModelRequest(
                firstRequest.messages(), List.of(), Map.of(),
                Optional.of(secondSchema));
        TurnSnapshot firstTurn = TurnSnapshot.capture(
                TurnId.of("turn_1"), run, "model",
                firstRequest, List.of(), NOW);
        TurnSnapshot secondTurn = TurnSnapshot.capture(
                TurnId.of("turn_1"), run, "model",
                secondRequest, List.of(), NOW);

        assertThat(firstTurn.outputSchemaDigest()).isPresent();
        assertThat(firstTurn.digest()).isNotEqualTo(secondTurn.digest());
    }

    @Test
    void toolOutputContractAndStructuredResultParticipateInDigests() {
        ToolSpec inputOnly = new ToolSpec(
                "lookup",
                "Lookup",
                "{\"type\":\"object\"}",
                Effects.recordedRead(),
                Set.of(),
                Map.of());
        ToolSpec structured = new ToolSpec(
                "lookup",
                "Lookup",
                "{\"type\":\"object\"}",
                JsonSchemaDialect.DRAFT_2020_12,
                Optional.of("{\"type\":\"object\"}"),
                Effects.recordedRead(),
                Set.of(),
                Map.of());

        assertThat(ToolContractDigests.schema(inputOnly))
                .isNotEqualTo(ToolContractDigests.schema(structured));
        assertThat(ToolContractDigests.contract(inputOnly))
                .isNotEqualTo(ToolContractDigests.contract(structured));

        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);
        RunSnapshot run = RunSnapshot.capture(
                RunId.of("run_1"), manifest, definition, Set.of(), NOW);
        AgentMessage plain = AgentMessage.tool(
                MessageId.of("tool_1"), ToolCallId.of("call_1"),
                "paid", Map.of("tool.name", "lookup"));
        AgentMessage withJson = AgentMessage.toolStructured(
                MessageId.of("tool_1"), ToolCallId.of("call_1"),
                "paid", "{\"status\":\"PAID\"}",
                Map.of("tool.name", "lookup"));
        TurnSnapshot plainTurn = TurnSnapshot.capture(
                TurnId.of("turn_1"), run, "model",
                new ModelRequest(List.of(plain), List.of(), Map.of()),
                List.of(), NOW);
        TurnSnapshot structuredTurn = TurnSnapshot.capture(
                TurnId.of("turn_1"), run, "model",
                new ModelRequest(List.of(withJson), List.of(), Map.of()),
                List.of(), NOW);

        assertThat(plainTurn.messagesDigest())
                .isNotEqualTo(structuredTurn.messagesDigest());
        assertThat(plainTurn.digest()).isNotEqualTo(structuredTurn.digest());

        ModelTool plainVisibleTool = new ModelTool(
                "lookup", "Lookup", "{\"type\":\"object\"}", Map.of());
        ModelTool structuredVisibleTool = new ModelTool(
                "lookup",
                "Lookup",
                "{\"type\":\"object\"}",
                JsonSchemaDialect.DRAFT_2020_12,
                Optional.of("{\"type\":\"object\"}"),
                Map.of());
        TurnSnapshot plainToolTurn = TurnSnapshot.capture(
                TurnId.of("turn_2"), run, "model",
                new ModelRequest(
                        List.of(AgentMessage.user(
                                MessageId.of("m1"), "lookup")),
                        List.of(plainVisibleTool),
                        Map.of()),
                List.of(), NOW);
        TurnSnapshot structuredToolTurn = TurnSnapshot.capture(
                TurnId.of("turn_2"), run, "model",
                new ModelRequest(
                        List.of(AgentMessage.user(
                                MessageId.of("m1"), "lookup")),
                        List.of(structuredVisibleTool),
                        Map.of()),
                List.of(), NOW);

        assertThat(plainToolTurn.visibleToolDigests())
                .isNotEqualTo(structuredToolTurn.visibleToolDigests());
    }

    @Test
    void inMemorySnapshotRecorderFailsClosedAtItsConfiguredCapacity() {
        Agent definition = simpleDefinition("agent", "instructions");
        ApplicationManifest manifest = ApplicationManifest.create(
                "app", "1.0.0", Set.of(ReliabilityLevel.GOVERNED),
                List.of(definition), NOW);
        GovernanceSnapshotRecorder recorder = new GovernanceSnapshotRecorder(
                manifest,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                1,
                1);
        AgentRequest request = AgentRequest.text("hello");
        RunId first = RunId.of("run_1");

        recorder.attestRun(new RunAttestationContext(
                first, definition, request, Set.of(), NOW))
                .toCompletableFuture().join();

        assertThatThrownBy(() -> recorder.attestRun(
                        new RunAttestationContext(
                                RunId.of("run_2"),
                                definition,
                                request,
                                Set.of(),
                                NOW))
                .toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("capacity");
        assertThat(recorder.runSnapshot(first)).isPresent();
        assertThat(recorder.runSnapshot(RunId.of("run_2"))).isEmpty();
    }

    private static LocalAgentRunnerOptions options(Set<String> capabilities) {
        return LocalAgentRunnerOptions.builder()
                .clock(Clock.fixed(NOW, ZoneOffset.UTC))
                .idGenerator(new DeterministicIdGenerator())
                .grantedCapabilities(capabilities)
                .build();
    }

    private static Agent simpleDefinition(
            String id, String instructions) {
        ScriptedModel model = new ScriptedModel("model")
                .enqueue(ModelResponse.completed(
                        AgentMessage.assistant(
                                MessageId.of("response_" + id),
                                "done",
                                List.of())));
        return Agent.builder()
                .id(id)
                .version("1.0.0")
                .instructions(instructions)
                .model(model)
                .build();
    }

    private static ModelResponse toolResponse(ToolCall call) {
        return new ModelResponse(
                AgentMessage.assistant(
                        MessageId.of("model_tool"), "", List.of(call)),
                Optional.of("provider_1"),
                "tool_calls",
                com.alibaba.compileflow.agent.api.model.ModelUsage.zero(),
                Map.of());
    }

    private static ContextSource governedSource(String digest) {
        return new ContextSource() {
            @Override
            public String id() {
                return "orders-context";
            }

            @Override
            public String version() {
                return "1.0.0";
            }

            @Override
            public Optional<String> artifactDigest() {
                return Optional.of(digest);
            }

            @Override
            public java.util.concurrent.CompletionStage<List<ContextItem>> load(
                    ContextSourceContext context) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
    }

    private static InputGuardrail governedInputGuardrail(String digest) {
        return new InputGuardrail() {
            @Override
            public String id() {
                return "pii-input";
            }

            @Override
            public String version() {
                return "1.0.0";
            }

            @Override
            public Optional<String> artifactDigest() {
                return Optional.of(digest);
            }

            @Override
            public CompletableFuture<GuardrailDecision> evaluate(
                    InputGuardrailContext context) {
                return CompletableFuture.completedFuture(
                        GuardrailDecision.pass());
            }
        };
    }
}
