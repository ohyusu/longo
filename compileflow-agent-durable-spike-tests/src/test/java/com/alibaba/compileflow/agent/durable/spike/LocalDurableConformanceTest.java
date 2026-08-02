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
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.api.runtime.AgentRunner;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.core.AgentIdGenerator;
import com.alibaba.compileflow.agent.core.AgentRunners;
import com.alibaba.compileflow.agent.core.LocalAgentRunnerOptions;
import com.alibaba.compileflow.agent.durable.DurableAgentDefinition;
import com.alibaba.compileflow.agent.durable.DurableAgentStateCodec;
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
import com.alibaba.compileflow.durable.runtime.internal.ProcessSegmentResult;
import com.alibaba.compileflow.durable.runtime.internal.compiler.CompiledDurableProgram;
import com.alibaba.compileflow.durable.runtime.internal.compiler.EffectDefinitionResolver;
import com.alibaba.compileflow.durable.runtime.internal.compiler.TbbpmDurableProgramCompiler;
import com.alibaba.compileflow.durable.testkit.DurableTestCompilation;
import com.alibaba.compileflow.engine.ProcessRef;
import com.alibaba.compileflow.engine.core.builder.converter.parser.ByteArrayFlowStreamSource;
import com.alibaba.compileflow.engine.tbbpm.builder.converter.parser.TbbpmStreamParser;
import com.alibaba.compileflow.engine.tbbpm.definition.TbbpmModel;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

/** Compares the shared semantic subset through the real Local and Durable runners. */
class LocalDurableConformanceTest {

    private static final ApplicationIdentity APPLICATION =
            new ApplicationIdentity("build-1", "a".repeat(64));

    @Test
    void recordedToolLoopProducesTheSameFacts() throws Exception {
        ToolCall read = new ToolCall(
                ToolCallId.of("call-conformance"), "catalog.read", "{}");
        List<ModelResponse> script = List.of(
                new ModelResponse(
                        AgentMessage.assistant(
                                MessageId.of("assistant-conformance-tool"),
                                "",
                                List.of(read)),
                        Optional.of("provider-response-1"),
                        "tool_calls",
                        new ModelUsage(7, 3, new BigDecimal("0.001")),
                        Map.of("provider.region", "test")),
                new ModelResponse(
                        AgentMessage.assistant(
                                MessageId.of("assistant-conformance-final"),
                                "Catalog item is available",
                                List.of()),
                        Optional.of("provider-response-2"),
                        "stop",
                        new ModelUsage(11, 5, new BigDecimal("0.002")),
                        Map.of("provider.region", "test")));
        assertConforms(
                RunBudget.defaults(),
                script,
                request("Read with both runners"),
                RunTermination.COMPLETED,
                "run.completed",
                2,
                1,
                0,
                0);
    }

    @Test
    void invalidArgumentsProduceTheSameFacts() throws Exception {
        ToolCall invalid = new ToolCall(
                ToolCallId.of("call-conformance-invalid"),
                "catalog.read",
                "[]");
        assertConforms(
                RunBudget.defaults(),
                List.of(
                        ModelResponse.completed(AgentMessage.assistant(
                                MessageId.of("assistant-conformance-invalid"),
                                "",
                                List.of(invalid))),
                        ModelResponse.completed(AgentMessage.assistant(
                                MessageId.of("assistant-conformance-recovered"),
                                "Recovered",
                                List.of()))),
                request("Reject the same invalid arguments"),
                RunTermination.COMPLETED,
                "run.completed",
                2,
                1,
                0,
                0);
    }

    @Test
    void providerAndInputBudgetsProduceTheSameFacts() throws Exception {
        ToolCall read = new ToolCall(
                ToolCallId.of("call-conformance-provider-budget"),
                "catalog.read",
                "{}");
        assertConforms(
                RunBudget.builder().maxProviderTurns(1).build(),
                List.of(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-conformance-provider-budget"),
                        "",
                        List.of(read)))),
                request("Exhaust the provider budget equally"),
                RunTermination.BUDGET_EXHAUSTED,
                "budget.provider-turns",
                1,
                1,
                0,
                0);
        assertConforms(
                RunBudget.builder().maxInputMessages(1).build(),
                List.of(),
                request("Exhaust the input budget equally"),
                RunTermination.BUDGET_EXHAUSTED,
                "budget.input-messages",
                1,
                0,
                0,
                0);
    }

    @Test
    void usageAndToolBudgetsProduceTheSameFacts() throws Exception {
        assertConforms(
                RunBudget.builder().maxOutputTokens(2).build(),
                List.of(new ModelResponse(
                        AgentMessage.assistant(
                                MessageId.of("assistant-conformance-usage"),
                                "Too expensive",
                                List.of()),
                        Optional.of("provider-response-budget"),
                        "stop",
                        ModelUsage.tokens(1, 3),
                        Map.of())),
                request("Exhaust the usage budget equally"),
                RunTermination.BUDGET_EXHAUSTED,
                "budget.output-tokens",
                1,
                0,
                0,
                0);

        ToolCall read = new ToolCall(
                ToolCallId.of("call-conformance-tool-budget"),
                "catalog.read",
                "{}");
        assertConforms(
                RunBudget.builder()
                        .maxToolCalls(0)
                        .maxExternalWrites(0)
                        .maxApprovalRequests(0)
                        .build(),
                List.of(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-conformance-tool-budget"),
                        "",
                        List.of(read)))),
                request("Exhaust the Tool budget equally"),
                RunTermination.BUDGET_EXHAUSTED,
                "budget.tool-calls",
                1,
                0,
                0,
                0);
    }

    @Test
    void writeAndApprovalBudgetsProduceTheSameFacts() throws Exception {
        ToolCall write = new ToolCall(
                ToolCallId.of("call-conformance-write-budget"),
                "order.create",
                "{\"requestId\":\"write-budget\"}");
        List<ModelResponse> script = List.of(
                ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("assistant-conformance-write-budget"),
                        "",
                        List.of(write))));
        assertConforms(
                RunBudget.builder().maxExternalWrites(0).build(),
                script,
                request("Exhaust the write budget equally"),
                RunTermination.BUDGET_EXHAUSTED,
                "budget.external-writes",
                1,
                1,
                0,
                0);
        assertConforms(
                RunBudget.builder().maxApprovalRequests(0).build(),
                script,
                request("Exhaust the approval budget equally"),
                RunTermination.BUDGET_EXHAUSTED,
                "budget.approval-requests",
                1,
                1,
                1,
                0);
    }

    @Test
    void approvedWriteProducesTheSameFacts() throws Exception {
        ToolCall write = new ToolCall(
                ToolCallId.of("call-conformance-approved-write"),
                "order.create",
                "{\"requestId\":\"approved-write\"}");
        assertConforms(
                RunBudget.defaults(),
                List.of(
                        ModelResponse.completed(AgentMessage.assistant(
                                MessageId.of("assistant-conformance-write"),
                                "",
                                List.of(write))),
                        ModelResponse.completed(AgentMessage.assistant(
                                MessageId.of("assistant-conformance-written"),
                                "Created",
                                List.of()))),
                request("Approve the same write"),
                RunTermination.COMPLETED,
                "run.completed",
                2,
                1,
                1,
                1);
    }

    private static void assertConforms(
            RunBudget budget,
            List<ModelResponse> script,
            AgentRequest request,
            RunTermination expectedTermination,
            String expectedReasonCode,
            int expectedProviderTurns,
            int expectedToolCalls,
            int expectedExternalWrites,
            int expectedApprovalCount) throws Exception {
        RunId runId = RunId.of("logical-run-conformance");
        Instant startedAt = Instant.parse("2100-01-01T00:00:00Z");
        Instant deadline = startedAt.plus(budget.maxDuration());
        List<ToolCallId> resultMessageIds = script.stream()
                .flatMap(response -> response.message().toolCalls().stream())
                .map(ToolCall::id)
                .toList();
        QueueModel localModel = new QueueModel(script);
        QueueModel durableModel = new QueueModel(script);
        DurableAgentDefinition localDefinition = artifact(localModel, budget);
        DurableAgentDefinition durableDefinition = artifact(durableModel, budget);

        assertThat(localDefinition.contractDigest())
                .isEqualTo(durableDefinition.contractDigest());
        assertThat(localDefinition.sourceDigest())
                .isEqualTo(durableDefinition.sourceDigest());

        List<ApprovalRequest> candidates = approvalRequests(
                localDefinition, script, runId, deadline);
        List<ApprovalRequest> expectedApprovalRequests = List.copyOf(
                candidates.subList(0, expectedApprovalCount));
        ArrayDeque<ApprovalRequest> durableApprovals = new ArrayDeque<>(
                expectedApprovalRequests);
        List<ApprovalRequest> localApprovals = new ArrayList<>();
        Instant approvedAt = startedAt.plusSeconds(1);

        AgentResult local;
        LocalAgentRunnerOptions localOptions = LocalAgentRunnerOptions.builder()
                .clock(Clock.fixed(startedAt, ZoneOffset.UTC))
                .executor(Runnable::run)
                .idGenerator(new ConformanceIds(
                        localDefinition.agent(),
                        runId,
                        resultMessageIds,
                        expectedApprovalRequests.stream()
                                .map(ApprovalRequest::approvalId)
                                .toList()))
                .approvalProvider(approval -> {
                    localApprovals.add(approval);
                    return CompletableFuture.completedFuture(
                            approved(approvedAt));
                })
                .build();
        try (AgentRunner runner = AgentRunners.local(localOptions)) {
            local = runner.run(localDefinition.agent(), request);
        }

        CompiledDurableProgram compiled = compile(durableDefinition);
        ProcessSegmentResult segment = compiled.program().start(
                startInput(durableDefinition, request, runId, deadline),
                durableDefinition.executionContext());
        long sequence = 0;
        while (!(segment instanceof ProcessSegmentResult.Completed)) {
            if (segment instanceof ProcessSegmentResult.EffectWaiting waiting) {
                segment = compiled.program().resume(
                        waiting.continuation(),
                        waiting.state(),
                        succeeded(
                                durableDefinition,
                                waiting,
                                ++sequence,
                                deadline),
                        durableDefinition.executionContext());
            } else if (segment instanceof ProcessSegmentResult.Waiting waiting) {
                ApprovalRequest approval = durableApprovals.removeFirst();
                segment = compiled.program().resume(
                        waiting.continuation(),
                        waiting.state(),
                        new BoundaryResult.WaitTriggered(
                                ++sequence,
                                waiting.waitRequest().boundaryId(),
                                "agent.tool.approved",
                                DurableAgentDefinition.approvalPayload(
                                        approval,
                                        approved(approvedAt),
                                        approvedAt)),
                        durableDefinition.executionContext());
            } else {
                throw new AssertionError(
                        "Unsupported conformance boundary: " + segment);
            }
        }
        ProcessSegmentResult.Completed completed =
                (ProcessSegmentResult.Completed) segment;
        Map<String, Object> durableResult = map(
                completed.output().get("result"));
        AgentLoopState durableState = DurableAgentStateCodec.decode(
                map(durableResult.get("agentState")), budget);

        assertThat(local.termination()).isEqualTo(expectedTermination);
        assertThat(local.metadata().get("reasonCode"))
                .isEqualTo(expectedReasonCode);
        assertThat(durableResult.get("runId")).isEqualTo(runId.value());
        assertThat(durableResult.get("termination"))
                .isEqualTo(local.termination().name());
        assertThat(durableResult.get("reasonCode"))
                .isEqualTo(local.metadata().get("reasonCode"));
        assertThat(durableResult.get("finalText")).isEqualTo(local.text());
        assertThat(durableState.messages()).isEqualTo(local.messages());
        assertThat(durableState.usage()).isEqualTo(local.usage());
        assertThat(durableState.providerTurns())
                .isEqualTo(expectedProviderTurns);
        assertThat(durableState.toolCalls()).isEqualTo(expectedToolCalls);
        assertThat(durableState.externalWrites())
                .isEqualTo(expectedExternalWrites);
        assertThat(durableState.approvalRequests())
                .isEqualTo(expectedApprovalCount);
        assertThat(localApprovals).isEqualTo(expectedApprovalRequests);
        assertThat(durableApprovals).isEmpty();
        assertThat(localModel.requests()).isEqualTo(durableModel.requests());
        assertThat(localModel.contexts())
                .extracting(
                        ModelCallContext::runId,
                        ModelCallContext::turnId,
                        ModelCallContext::deadline)
                .containsExactlyElementsOf(durableModel.contexts().stream()
                        .map(context -> Tuple.tuple(
                                context.runId(),
                                context.turnId(),
                                context.deadline()))
                        .toList());
    }

    private static List<ApprovalRequest> approvalRequests(
            DurableAgentDefinition definition,
            List<ModelResponse> script,
            RunId runId,
            Instant deadline) {
        List<ApprovalRequest> result = new ArrayList<>();
        for (int index = 0; index < script.size(); index++) {
            TurnId turnId = TurnId.of(
                    runId.value() + "_turn_" + (index + 1));
            for (ToolCall call : script.get(index).message().toolCalls()) {
                if (definition.agent().findTool(call.toolName())
                        .flatMap(tool -> tool.spec().effect().approvalPolicy())
                        .isPresent()) {
                    result.add(definition.approvalRequest(
                            runId, turnId, call, deadline));
                }
            }
        }
        return List.copyOf(result);
    }

    private static ApprovalDecision approved(Instant decidedAt) {
        return new ApprovalDecision(
                ApprovalDecision.Outcome.APPROVED,
                "operator-conformance",
                "Approved exact call",
                decidedAt);
    }

    private static BoundaryResult.EffectSucceeded succeeded(
            DurableAgentDefinition definition,
            ProcessSegmentResult.EffectWaiting waiting,
            long sequence,
            Instant deadline) throws Exception {
        ProcessEffectBinding binding = definition.effectBindings().stream()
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
                        new ProcessRunId("durable-run-conformance"),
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
            DurableAgentDefinition definition,
            AgentRequest request,
            RunId runId,
            Instant deadline) {
        return definition.startCommand(
                        request,
                        runId,
                        deadline.minus(definition.agent().budget().maxDuration()),
                        "start-" + runId.value(),
                        new ProcessActor("test"))
                .input();
    }

    private static CompiledDurableProgram compile(
            DurableAgentDefinition definition) {
        EffectDefinitionResolver effects = ref -> definition.effectBindings()
                .stream()
                .map(binding -> binding.definition())
                .filter(effect -> effect.ref().equals(ref))
                .findFirst();
        return new TbbpmDurableProgramCompiler(
                        DurableTestCompilation.config(), effects)
                .compile(parse(definition.processDefinition().content()),
                        LocalDurableConformanceTest.class.getClassLoader());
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
                (invocation, context) ->
                        ToolResult.successJson("{\"available\":true}"));
        DurableToolEffectBinding writeBinding = new DurableToolEffectBinding(
                new ProcessEffectRef("agent.tool.order-create", "1"),
                write,
                new EffectRetryDefinition(
                        3, 0, Duration.ofMinutes(5), Duration.ofSeconds(1)),
                (invocation, context) ->
                        ToolResult.successJson("{\"orderId\":\"order-1\"}"));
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private static final class ConformanceIds implements AgentIdGenerator {

        private final RunId runId;
        private final ArrayDeque<MessageId> messageIds;
        private final ArrayDeque<String> approvalIds;
        private long eventSequence;

        private ConformanceIds(
                Agent agent,
                RunId runId,
                List<ToolCallId> toolCallIds,
                List<String> approvalIds) {
            this.runId = runId;
            this.messageIds = new ArrayDeque<>();
            this.approvalIds = new ArrayDeque<>(approvalIds);
            messageIds.add(MessageId.of("system_" + digest(
                    agent.id().value() + '\n'
                            + agent.version() + '\n'
                            + agent.instructions())));
            toolCallIds.stream()
                    .map(id -> MessageId.of("tool_" + digest(id.value())))
                    .forEach(messageIds::add);
        }

        @Override
        public RunId newRunId() {
            return runId;
        }

        @Override
        public TurnId newTurnId(RunId owningRunId, int turnNumber) {
            return TurnId.of(
                    owningRunId.value() + "_turn_" + turnNumber);
        }

        @Override
        public MessageId newMessageId() {
            return messageIds.removeFirst();
        }

        @Override
        public String newEventId() {
            return "event-conformance-" + ++eventSequence;
        }

        @Override
        public String newApprovalId() {
            return approvalIds.removeFirst();
        }
    }

    private static final class QueueModel implements AgentModel {

        private final ArrayDeque<ModelResponse> responses;
        private final List<ModelCallContext> contexts = new ArrayList<>();
        private final List<ModelRequest> requests = new ArrayList<>();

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
