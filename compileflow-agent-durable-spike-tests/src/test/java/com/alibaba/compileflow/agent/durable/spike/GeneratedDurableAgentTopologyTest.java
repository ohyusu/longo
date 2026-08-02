package com.alibaba.compileflow.agent.durable.spike;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalRequest;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.durable.DurableAgentDefinition;
import com.alibaba.compileflow.agent.durable.DurableProviderEffectBinding;
import com.alibaba.compileflow.agent.durable.DurableToolEffectBinding;
import com.alibaba.compileflow.durable.api.application.ApplicationIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectIdempotencyMode;
import com.alibaba.compileflow.durable.api.effect.EffectRetryDefinition;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectBinding;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectContext;
import com.alibaba.compileflow.durable.api.model.ProcessActor;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import com.alibaba.compileflow.durable.api.model.ProcessRunId;
import com.alibaba.compileflow.durable.runtime.internal.BoundaryResult;
import com.alibaba.compileflow.durable.runtime.internal.ContinuationDescriptor;
import com.alibaba.compileflow.durable.runtime.internal.ProcessSegmentResult;
import com.alibaba.compileflow.durable.runtime.internal.compiler.CompiledDurableProgram;
import com.alibaba.compileflow.durable.runtime.internal.compiler.EffectDefinitionResolver;
import com.alibaba.compileflow.durable.runtime.internal.compiler.TbbpmDurableProgramCompiler;
import com.alibaba.compileflow.durable.testkit.DurableTestCompilation;
import com.alibaba.compileflow.engine.ProcessRef;
import com.alibaba.compileflow.engine.core.builder.converter.parser.ByteArrayFlowStreamSource;
import com.alibaba.compileflow.engine.tbbpm.builder.converter.parser.TbbpmStreamParser;
import com.alibaba.compileflow.engine.tbbpm.definition.TbbpmModel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Proves the production artifact against CompileFlow's strict compiler. */
class GeneratedDurableAgentTopologyTest {

    private static final ApplicationIdentity APPLICATION =
            new ApplicationIdentity("build-1", "a".repeat(64));

    @Test
    void generatedArtifactCompilesWithEveryExactBoundary() {
        DurableAgentDefinition artifact = artifact();
        EffectDefinitionResolver effects = ref -> artifact.effectBindings()
                .stream()
                .map(binding -> binding.definition())
                .filter(definition -> definition.ref().equals(ref))
                .findFirst();

        var compiled = new TbbpmDurableProgramCompiler(
                        DurableTestCompilation.config(), effects)
                .compile(parse(artifact.processDefinition().content()),
                        getClass().getClassLoader());

        assertThat(compiled.preparedPlan().effects())
                .containsOnlyKeys(
                        "providerTurn", "executeToolT0", "executeToolT1");
        assertThat(compiled.program().descriptor()
                        .requireContinuation("after:effect:providerTurn")
                        .expectedFramePath())
                .containsExactly(new ContinuationDescriptor.FrameDescriptor(
                        "agentLoop",
                        ContinuationDescriptor.FrameKind.WHILE,
                        artifact.agent().budget().maxProviderTurns() + 1));
        assertThat(compiled.program().descriptor()
                        .requireContinuation("after:wait:approveToolT1")
                        .expectedFramePath())
                .containsExactly(
                        new ContinuationDescriptor.FrameDescriptor(
                                "agentLoop",
                                ContinuationDescriptor.FrameKind.WHILE,
                                artifact.agent().budget().maxProviderTurns() + 1),
                        new ContinuationDescriptor.FrameDescriptor(
                                "toolLoop",
                                ContinuationDescriptor.FrameKind.FOR_EACH,
                                null));
    }

    @Test
    void compiledProgramCompletesAcrossProviderAndRecordedToolBoundaries()
            throws Exception {
        ToolCall read = new ToolCall(
                ToolCallId.of("call-read-1"), "catalog.read", "{}");
        QueueModel model = new QueueModel(List.of(
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-tools"), "", List.of(read))),
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-final"), "Order is ready", List.of()))));
        DurableAgentDefinition artifact = artifact(model);
        CompiledDurableProgram compiled = compile(artifact);
        RunId logicalRun = RunId.of("logical-run-7");
        Instant deadline = Instant.now().plusSeconds(30);
        AgentRequest request = new AgentRequest(
                List.of(AgentMessage.user(
                        MessageId.of("user-1"), "Read the catalog")),
                Optional.empty(),
                Map.of("tenant", "tenant-1"));

        ProcessSegmentResult.EffectWaiting provider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().start(
                        startInput(artifact, request, logicalRun, deadline),
                        artifact.executionContext());
        assertThat(provider.effectRequest().effect().name())
                .isEqualTo("agent.provider.order");

        ProcessSegmentResult.EffectWaiting tool =
                (ProcessSegmentResult.EffectWaiting) compiled.program().resume(
                        provider.continuation(),
                        provider.state(),
                        succeeded(artifact, provider, 1, deadline),
                        artifact.executionContext());
        assertThat(tool.effectRequest().effect().name())
                .isEqualTo("agent.tool.catalog-read");
        assertThat(tool.effectRequest().input())
                .extractingByKey("toolCall")
                .satisfies(value -> assertThat(
                        ((Map<?, ?>) value).get("runId"))
                        .isEqualTo(logicalRun.value()));

        ProcessSegmentResult.EffectWaiting secondProvider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().resume(
                        tool.continuation(),
                        tool.state(),
                        succeeded(artifact, tool, 2, deadline),
                        artifact.executionContext());
        ProcessSegmentResult.Completed completed =
                (ProcessSegmentResult.Completed) compiled.program().resume(
                        secondProvider.continuation(),
                        secondProvider.state(),
                        succeeded(artifact, secondProvider, 3, deadline),
                        artifact.executionContext());

        Map<?, ?> result = (Map<?, ?>) completed.output().get("result");
        assertThat(result.get("runId")).isEqualTo(logicalRun.value());
        assertThat(result.get("termination")).isEqualTo("COMPLETED");
        assertThat(result.get("finalText")).isEqualTo("Order is ready");
        assertThat(model.contexts())
                .extracting(context -> context.runId().value())
                .containsExactly(logicalRun.value(), logicalRun.value());
    }

    @Test
    void compiledProgramResumesAnExactApprovalBeforeTheWriteEffect()
            throws Exception {
        ToolCall write = new ToolCall(
                ToolCallId.of("call-write-1"),
                "order.create",
                "{\"requestId\":\"request-1\"}");
        QueueModel model = new QueueModel(List.of(
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-write"), "", List.of(write))),
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-done"), "Created", List.of()))));
        DurableAgentDefinition artifact = artifact(model);
        CompiledDurableProgram compiled = compile(artifact);
        RunId runId = RunId.of("logical-run-approval");
        Instant deadline = Instant.now().plusSeconds(30);
        AgentRequest request = new AgentRequest(
                List.of(AgentMessage.user(
                        MessageId.of("user-approval"), "Create the order")),
                Optional.empty(),
                Map.of());

        ProcessSegmentResult.EffectWaiting provider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().start(
                        startInput(artifact, request, runId, deadline),
                        artifact.executionContext());
        ProcessSegmentResult.Waiting approval =
                (ProcessSegmentResult.Waiting) compiled.program().resume(
                        provider.continuation(),
                        provider.state(),
                        succeeded(artifact, provider, 1, deadline),
                        artifact.executionContext());
        assertThat(approval.waitRequest().boundaryId())
                .isEqualTo("approveToolT1");

        ApprovalRequest expected = artifact.approvalRequest(
                runId,
                com.alibaba.compileflow.agent.api.identity.TurnId.of(
                        runId.value() + "_turn_1"),
                write,
                deadline);
        Instant resumedAt = Instant.now();
        ApprovalDecision decision = new ApprovalDecision(
                ApprovalDecision.Outcome.APPROVED,
                "operator-1",
                "Reviewed exact arguments",
                resumedAt);
        ProcessSegmentResult.EffectWaiting writeEffect =
                (ProcessSegmentResult.EffectWaiting) compiled.program().resume(
                        approval.continuation(),
                        approval.state(),
                        new BoundaryResult.WaitTriggered(
                                2,
                                approval.waitRequest().boundaryId(),
                                "agent.tool.approved",
                                DurableAgentDefinition.approvalPayload(
                                        expected, decision, resumedAt)),
                        artifact.executionContext());

        assertThat(writeEffect.effectRequest().effect().name())
                .isEqualTo("agent.tool.order-create");
        assertThat(((Map<?, ?>) writeEffect.effectRequest().input()
                        .get("toolCall")).get("runId"))
                .isEqualTo(runId.value());
        ProcessSegmentResult.EffectWaiting secondProvider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().resume(
                        writeEffect.continuation(),
                        writeEffect.state(),
                        succeeded(artifact, writeEffect, 3, deadline),
                        artifact.executionContext());
        ProcessSegmentResult.Completed completed =
                (ProcessSegmentResult.Completed) compiled.program().resume(
                        secondProvider.continuation(),
                        secondProvider.state(),
                        succeeded(artifact, secondProvider, 4, deadline),
                        artifact.executionContext());
        assertThat(((Map<?, ?>) completed.output().get("result"))
                        .get("termination"))
                .isEqualTo("COMPLETED");
    }

    @Test
    void invalidArgumentsBecomeTranscriptEvidenceWithoutToolDispatch()
            throws Exception {
        ToolCall invalid = new ToolCall(
                ToolCallId.of("call-invalid"), "catalog.read", "[]");
        QueueModel model = new QueueModel(List.of(
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-invalid"), "", List.of(invalid))),
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-recovered"), "Recovered", List.of()))));
        DurableAgentDefinition artifact = artifact(model);
        CompiledDurableProgram compiled = compile(artifact);
        Instant deadline = Instant.now().plusSeconds(30);

        ProcessSegmentResult.EffectWaiting firstProvider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().start(
                        startInput(
                                artifact,
                                request("Use invalid arguments"),
                                RunId.of("logical-run-invalid"),
                                deadline),
                        artifact.executionContext());
        ProcessSegmentResult.EffectWaiting secondProvider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().resume(
                        firstProvider.continuation(),
                        firstProvider.state(),
                        succeeded(artifact, firstProvider, 1, deadline),
                        artifact.executionContext());

        assertThat(secondProvider.effectRequest().effect().name())
                .isEqualTo("agent.provider.order");
        succeeded(artifact, secondProvider, 2, deadline);
        AgentMessage toolResult = model.requests().get(1).messages().stream()
                .filter(message -> message.inResponseTo().isPresent())
                .findFirst()
                .orElseThrow();
        assertThat(toolResult.metadata())
                .containsEntry("tool.error-code", "TOOL_ARGUMENTS_INVALID");
    }

    @Test
    void providerBudgetEndsAsAnAgentOutcomeBeforeAnotherDispatch()
            throws Exception {
        ToolCall read = new ToolCall(
                ToolCallId.of("call-budget"), "catalog.read", "{}");
        QueueModel model = new QueueModel(List.of(
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-budget"), "", List.of(read)))));
        RunBudget budget = RunBudget.builder()
                .maxProviderTurns(1)
                .build();
        DurableAgentDefinition artifact = artifact(model, budget);
        CompiledDurableProgram compiled = compile(artifact);
        Instant deadline = Instant.now().plusSeconds(30);

        ProcessSegmentResult.EffectWaiting provider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().start(
                        startInput(
                                artifact,
                                request("Read once"),
                                RunId.of("logical-run-budget"),
                                deadline),
                        artifact.executionContext());
        ProcessSegmentResult.EffectWaiting tool =
                (ProcessSegmentResult.EffectWaiting) compiled.program().resume(
                        provider.continuation(),
                        provider.state(),
                        succeeded(artifact, provider, 1, deadline),
                        artifact.executionContext());
        ProcessSegmentResult.Completed completed =
                (ProcessSegmentResult.Completed) compiled.program().resume(
                        tool.continuation(),
                        tool.state(),
                        succeeded(artifact, tool, 2, deadline),
                        artifact.executionContext());

        Map<?, ?> result = (Map<?, ?>) completed.output().get("result");
        assertThat(result.get("termination"))
                .isEqualTo("BUDGET_EXHAUSTED");
        assertThat(result.get("reasonCode"))
                .isEqualTo("budget.provider-turns");
        assertThat(model.contexts()).hasSize(1);
    }

    @Test
    void providerInputBudgetEndsBeforeAnyEffectDispatch() throws Exception {
        RunBudget budget = RunBudget.builder()
                .maxInputMessages(1)
                .build();
        DurableAgentDefinition artifact = artifact(new UnusedModel(), budget);
        CompiledDurableProgram compiled = compile(artifact);

        ProcessSegmentResult.Completed completed =
                (ProcessSegmentResult.Completed) compiled.program().start(
                        startInput(
                                artifact,
                                request("This becomes system plus user"),
                                RunId.of("logical-run-input-budget"),
                                Instant.now().plusSeconds(30)),
                        artifact.executionContext());

        Map<?, ?> result = (Map<?, ?>) completed.output().get("result");
        assertThat(result.get("termination")).isEqualTo("BUDGET_EXHAUSTED");
        assertThat(result.get("reasonCode"))
                .isEqualTo("budget.input-messages");
    }

    @Test
    void expiredRunEndsAsAnAgentOutcomeWithoutProviderDispatch()
            throws Exception {
        DurableAgentDefinition artifact = artifact(new UnusedModel());
        CompiledDurableProgram compiled = compile(artifact);
        Instant expired = Instant.parse("2000-01-01T00:00:00Z");

        ProcessSegmentResult.EffectWaiting provider =
                (ProcessSegmentResult.EffectWaiting) compiled.program().start(
                        startInput(
                                artifact,
                                request("Do not dispatch"),
                                RunId.of("logical-run-expired"),
                                expired),
                        artifact.executionContext());
        ProcessSegmentResult.Completed completed =
                (ProcessSegmentResult.Completed) compiled.program().resume(
                        provider.continuation(),
                        provider.state(),
                        succeeded(artifact, provider, 1, expired),
                        artifact.executionContext());

        Map<?, ?> result = (Map<?, ?>) completed.output().get("result");
        assertThat(result.get("termination")).isEqualTo("BUDGET_EXHAUSTED");
        assertThat(result.get("reasonCode")).isEqualTo("budget.duration");
    }

    private static BoundaryResult.EffectSucceeded succeeded(
            DurableAgentDefinition artifact,
            ProcessSegmentResult.EffectWaiting waiting,
            long sequence,
            Instant deadline) throws Exception {
        ProcessEffectBinding binding = artifact.effectBindings().stream()
                .filter(candidate -> candidate.definition().ref()
                        .equals(waiting.effectRequest().effect()))
                .findFirst()
                .orElseThrow();
        String key = binding.definition().idempotency()
                        == EffectIdempotencyMode.KEYED
                ? "provider-key-" + sequence
                : null;
        Map<String, Object> output = binding.execute(
                waiting.effectRequest().input(),
                new ProcessEffectContext(
                        new ProcessRunId("durable-run-7"),
                        "effect-" + sequence,
                        binding.definition().ref(),
                        sequence,
                        1,
                        key,
                        deadline,
                        APPLICATION));
        return new BoundaryResult.EffectSucceeded(
                sequence, waiting.effectRequest().boundaryId(), output);
    }

    private static Map<String, Object> startInput(
            DurableAgentDefinition artifact,
            AgentRequest request,
            RunId runId,
            Instant deadline) {
        return artifact.startCommand(
                        request,
                        runId,
                        deadline.minus(artifact.agent().budget().maxDuration()),
                        "start-" + runId.value(),
                        new ProcessActor("test"))
                .input();
    }

    private static CompiledDurableProgram compile(
            DurableAgentDefinition artifact) {
        EffectDefinitionResolver effects = ref -> artifact.effectBindings()
                .stream()
                .map(binding -> binding.definition())
                .filter(definition -> definition.ref().equals(ref))
                .findFirst();
        return new TbbpmDurableProgramCompiler(
                        DurableTestCompilation.config(), effects)
                .compile(parse(artifact.processDefinition().content()),
                        GeneratedDurableAgentTopologyTest.class.getClassLoader());
    }

    private static DurableAgentDefinition artifact() {
        return artifact(new UnusedModel());
    }

    private static DurableAgentDefinition artifact(AgentModel model) {
        return artifact(model, RunBudget.defaults());
    }

    private static DurableAgentDefinition artifact(
            AgentModel model, RunBudget budget) {
        Tool read = Tool.builder("catalog.read")
                .description("Reads one catalog item")
                .effect(Effects.recordedRead())
                .synchronous((invocation, context) ->
                        ToolResult.successJson("{\"available\":true}"))
                .build();
        Tool write = Tool.builder("order.create")
                .description("Creates one order")
                .effect(Effects.idempotentWrite("requestId")
                        .requiringApproval("orders.production"))
                .synchronous((invocation, context) ->
                        ToolResult.successJson("{\"orderId\":\"order-1\"}"))
                .build();
        Agent agent = Agent.builder()
                .id("order-agent")
                .version("1.0.0")
                .instructions("Read the catalog, then create the requested order.")
                .model(model)
                .tools(List.of(read, write))
                .budget(budget)
                .build();
        DurableProviderEffectBinding provider =
                new DurableProviderEffectBinding(
                        new ProcessEffectRef("agent.provider.order", "1"),
                        agent,
                        Duration.ofMinutes(2));
        DurableToolEffectBinding readBinding = new DurableToolEffectBinding(
                new ProcessEffectRef("agent.tool.catalog-read", "1"),
                read,
                new EffectRetryDefinition(
                        3, 0, Duration.ofMinutes(5), Duration.ofSeconds(1)),
                (invocation, context) -> ToolResult.success("unused"));
        DurableToolEffectBinding writeBinding = new DurableToolEffectBinding(
                new ProcessEffectRef("agent.tool.order-create", "1"),
                write,
                new EffectRetryDefinition(
                        3, 0, Duration.ofMinutes(5), Duration.ofSeconds(1)),
                (invocation, context) -> ToolResult.success("unused"));
        return new DurableAgentDefinition(
                ProcessRef.version("agents", "order-agent", "1.0.0"),
                agent,
                provider,
                List.of(readBinding, writeBinding),
                Set.of());
    }

    private static TbbpmModel parse(String xml) {
        return TbbpmStreamParser.getInstance().parse(
                ByteArrayFlowStreamSource.of(
                        "generated-agent.xml",
                        xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static AgentRequest request(String text) {
        return new AgentRequest(
                List.of(AgentMessage.user(
                        MessageId.of("user-" + digest(text)), text)),
                Optional.empty(),
                Map.of());
    }

    private static String digest(String value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(
                            value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(
                    "SHA-256 is required by Java", impossible);
        }
    }

    private static final class UnusedModel implements AgentModel {

        @Override
        public String id() {
            return "unused-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            throw new AssertionError("The topology compiler must not call the model");
        }
    }

    private static final class QueueModel implements AgentModel {

        private final ArrayDeque<ModelResponse> responses;
        private final java.util.ArrayList<ModelCallContext> contexts =
                new java.util.ArrayList<>();
        private final java.util.ArrayList<ModelRequest> requests =
                new java.util.ArrayList<>();

        private QueueModel(List<ModelResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public String id() {
            return "queue-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            contexts.add(context);
            requests.add(request);
            return CompletableFuture.completedFuture(responses.removeFirst());
        }

        private List<ModelCallContext> contexts() {
            return List.copyOf(contexts);
        }

        private List<ModelRequest> requests() {
            return List.copyOf(requests);
        }
    }
}
