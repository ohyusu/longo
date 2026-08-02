package com.alibaba.compileflow.agent.durable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.JsonOutputSchema;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelExecutionException;
import com.alibaba.compileflow.agent.api.model.ModelFailureKind;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.durable.api.application.ApplicationIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectAttemptSemantics;
import com.alibaba.compileflow.durable.api.effect.EffectExecutionKind;
import com.alibaba.compileflow.durable.api.effect.EffectIdempotencyMode;
import com.alibaba.compileflow.durable.api.effect.KnownEffectFailureException;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectContext;
import com.alibaba.compileflow.durable.api.effect.UnknownOutcomeStrategy;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import com.alibaba.compileflow.durable.api.model.ProcessRunId;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class DurableProviderEffectBindingTest {

    private static final ProcessEffectRef REF =
            new ProcessEffectRef("agent.provider.turn", "1");
    private static final ApplicationIdentity APPLICATION =
            new ApplicationIdentity("build-1", "a".repeat(64));
    private static final Instant RUN_DEADLINE =
            Instant.parse("2100-01-01T00:00:00Z");

    @Test
    void preservesTheExactProviderRequestAndAuthoritativeResponse() throws Exception {
        Tool tool = tool();
        ToolCall call = new ToolCall(
                ToolCallId.of("call-1"),
                tool.spec().name(),
                "{\"requestId\":\"key-1\"}",
                Map.of("provider.index", "0"));
        ModelResponse response = new ModelResponse(
                new AgentMessage(
                        MessageId.of("assistant-1"),
                        com.alibaba.compileflow.agent.api.message.MessageRole.ASSISTANT,
                        "I'll create it.",
                        List.of(call),
                        Optional.empty(),
                        Optional.empty(),
                        Map.of("provider.content", "text")),
                Optional.of("response-7"),
                "tool_calls",
                new ModelUsage(11, 7, new BigDecimal("0.0042")),
                Map.of("provider.region", "test"));
        CapturingModel model = CapturingModel.completed(response);
        Agent agent = agent(model, tool);
        DurableProviderEffectBinding binding =
                new DurableProviderEffectBinding(REF, agent, Duration.ofMinutes(2));
        List<AgentMessage> messages = List.of(
                AgentMessage.system(MessageId.of("system-1"), "Act safely."),
                AgentMessage.user(MessageId.of("user-1"), "Create order 1"));

        Map<String, Object> output = binding.execute(
                DurableProviderEffectBinding.input(
                        RunId.of("logical-run-1"),
                        TurnId.of("turn-1"),
                        RUN_DEADLINE,
                        messages),
                execution(REF, Instant.now().plusSeconds(5)));

        assertThat(DurableProviderEffectBinding.result(output)).isEqualTo(response);
        assertThat(model.request.messages()).isEqualTo(messages);
        assertThat(model.request.tools()).containsExactly(ModelTool.from(tool.spec()));
        assertThat(model.request.options()).isEqualTo(agent.modelOptions());
        assertThat(model.request.outputSchema()).isEqualTo(agent.outputSchema());
        assertThat(model.context.runId().value()).isEqualTo("logical-run-1");
        assertThat(model.context.turnId()).isEqualTo(TurnId.of("turn-1"));
        assertThat(binding.definition().kind())
                .isEqualTo(EffectExecutionKind.EXTERNAL);
        assertThat(binding.definition().attemptSemantics())
                .isEqualTo(EffectAttemptSemantics.AT_MOST_ONCE);
        assertThat(binding.definition().idempotency())
                .isEqualTo(EffectIdempotencyMode.NONE);
        assertThat(binding.definition().unknownOutcome())
                .isEqualTo(UnknownOutcomeStrategy.MANUAL_REVIEW);
    }

    @Test
    void expiredRunBecomesAnAgentOutcomeBeforeProviderDispatch()
            throws Exception {
        CapturingModel model = CapturingModel.completed(validResponse());
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF, agent(model, tool()), Duration.ofSeconds(30));
        Map<String, Object> expired = DurableProviderEffectBinding.input(
                RunId.of("run-expired"),
                TurnId.of("turn-expired"),
                Instant.parse("2000-01-01T00:00:00Z"),
                List.of(
                        AgentMessage.system(
                                MessageId.of("system-expired"), "System"),
                        AgentMessage.user(
                                MessageId.of("user-expired"), "Create")));

        Map<String, Object> output = binding.execute(
                expired, execution(REF, RUN_DEADLINE));

        assertThat(DurableAgentCodec.map(
                        output.get("agentFailure"), "agentFailure"))
                .containsEntry("termination", "BUDGET_EXHAUSTED")
                .containsEntry("reasonCode", "budget.duration");
        assertThat(model.request).isNull();
    }

    @Test
    void clampsProviderContextToTheGlobalRunDeadline() throws Exception {
        CapturingModel model = CapturingModel.completed(validResponse());
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF, agent(model, tool()), Duration.ofSeconds(30));
        Instant runDeadline = RUN_DEADLINE;
        Map<String, Object> input = DurableProviderEffectBinding.input(
                RunId.of("run-clamped"),
                TurnId.of("turn-clamped"),
                runDeadline,
                List.of(
                        AgentMessage.system(
                                MessageId.of("system-clamped"), "System"),
                        AgentMessage.user(
                                MessageId.of("user-clamped"), "Create")));

        binding.execute(
                input, execution(REF, runDeadline.plusSeconds(20)));

        assertThat(model.context.deadline()).isEqualTo(runDeadline);
    }

    @Test
    void recordsUnknownToolForDeterministicToolPreflight() throws Exception {
        ToolCall unknown = new ToolCall(
                ToolCallId.of("call-unknown"), "shell.exec", "{}");
        ModelResponse response = ModelResponse.completed(
                AgentMessage.assistant(
                        MessageId.of("assistant-1"), "", List.of(unknown)));
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF,
                agent(CapturingModel.completed(response), tool()),
                Duration.ofSeconds(30));

        ModelResponse recorded = DurableProviderEffectBinding.result(
                binding.execute(
                        input(), execution(REF, Instant.now().plusSeconds(5))));

        assertThat(recorded).isEqualTo(response);
    }

    @Test
    void recordsResponseRoleForTheSharedReducerToValidate() throws Exception {
        ModelResponse response = ModelResponse.completed(
                AgentMessage.user(MessageId.of("provider-user"), "invalid"));
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF,
                agent(CapturingModel.completed(response), tool()),
                Duration.ofSeconds(30));

        ModelResponse recorded = DurableProviderEffectBinding.result(
                binding.execute(
                        input(), execution(REF, Instant.now().plusSeconds(5))));

        assertThat(recorded).isEqualTo(response);
    }

    @Test
    void portableInputRejectsUnknownFields() {
        CapturingModel model = CapturingModel.completed(validResponse());
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF,
                agent(model, tool()),
                Duration.ofSeconds(30));
        Map<String, Object> corrupted = new LinkedHashMap<>(input());
        corrupted.put("unversionedExtension", "must-not-be-ignored");

        assertThatThrownBy(() -> binding.execute(
                        corrupted, execution(REF, Instant.now().plusSeconds(5))))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("AGENT_PROVIDER_INPUT_INVALID");
        assertThat(model.request).isNull();

        assertThatThrownBy(() -> binding.execute(
                        null, execution(REF, Instant.now().plusSeconds(5))))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("AGENT_PROVIDER_INPUT_INVALID");
        assertThat(model.request).isNull();
    }

    @Test
    void invalidEffectiveTranscriptFailsBeforeProviderDispatch() {
        CapturingModel model = CapturingModel.completed(validResponse());
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF, agent(model, tool()), Duration.ofSeconds(30));
        ToolCall unresolved = new ToolCall(
                ToolCallId.of("call-pending"), "order.create", "{}");
        Map<String, Object> pending = DurableProviderEffectBinding.input(
                RunId.of("run-1"),
                TurnId.of("turn-1"),
                RUN_DEADLINE,
                List.of(
                        AgentMessage.system(MessageId.of("system-1"), "System"),
                        AgentMessage.assistant(
                                MessageId.of("assistant-pending"),
                                "",
                                List.of(unresolved))));

        assertThatThrownBy(() -> binding.execute(
                        pending, execution(REF, Instant.now().plusSeconds(5))))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("AGENT_PROVIDER_INPUT_INVALID");
        assertThat(model.request).isNull();
    }

    @Test
    void sharedInputBudgetFailsBeforeProviderDispatch() {
        CapturingModel model = CapturingModel.completed(validResponse());
        RunBudget tiny = RunBudget.builder()
                .maxInputCharacters(32)
                .build();
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF, agent(model, tool(), tiny), Duration.ofSeconds(30));

        assertThatThrownBy(() -> binding.execute(
                        input(), execution(REF, Instant.now().plusSeconds(5))))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("budget.input-characters");
        assertThat(model.request).isNull();
    }

    @Test
    void contextIdentityMismatchFailsBeforeProviderDispatch() {
        CapturingModel model = CapturingModel.completed(validResponse());
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF, agent(model, tool()), Duration.ofSeconds(30));

        assertThatThrownBy(() -> binding.execute(
                        input(),
                        execution(
                                new ProcessEffectRef("agent.provider.other", "1"),
                                Instant.now().plusSeconds(5))))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("AGENT_PROVIDER_CONTEXT_MISMATCH");
        assertThat(model.request).isNull();
    }

    @Test
    void elapsedDeadlineCancelsTheProviderAndPublishesCancellation() {
        CompletableFuture<ModelResponse> pending = new CompletableFuture<>();
        CapturingModel model = new CapturingModel(pending);
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF, agent(model, tool()), Duration.ofSeconds(30));

        assertThatThrownBy(() -> binding.execute(
                        input(), execution(REF, Instant.now().minusSeconds(1))))
                .isInstanceOf(TimeoutException.class);
        assertThat(pending).isCancelled();
        assertThat(model.context.cancellationToken().isCancellationRequested())
                .isTrue();
    }

    @Test
    void provenProviderRejectionIsAKnownDurableFailure() {
        ModelExecutionException rejected = new ModelExecutionException(
                ModelFailureKind.TERMINAL,
                "MODEL_AUTH_REJECTED",
                "Provider rejected the request before accepting it");
        CompletableFuture<ModelResponse> failed = new CompletableFuture<>();
        failed.completeExceptionally(rejected);
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF,
                agent(new CapturingModel(failed), tool()),
                Duration.ofSeconds(30));

        assertThatThrownBy(() -> binding.execute(
                        input(), execution(REF, Instant.now().plusSeconds(5))))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure ->
                        ((KnownEffectFailureException) failure).getErrorCode())
                .isEqualTo("MODEL_AUTH_REJECTED");
    }

    @Test
    void uncertainProviderFailureRemainsUnknownToDurable() {
        ModelExecutionException unknown = new ModelExecutionException(
                ModelFailureKind.UNKNOWN,
                "MODEL_RESPONSE_LOST",
                "Provider acceptance and billing are unknown");
        CompletableFuture<ModelResponse> failed = new CompletableFuture<>();
        failed.completeExceptionally(unknown);
        DurableProviderEffectBinding binding = new DurableProviderEffectBinding(
                REF,
                agent(new CapturingModel(failed), tool()),
                Duration.ofSeconds(30));

        assertThatThrownBy(() -> binding.execute(
                        input(), execution(REF, Instant.now().plusSeconds(5))))
                .isSameAs(unknown);
    }

    @Test
    void contractDigestDoesNotDependOnMetadataInsertionOrder() {
        Tool first = toolWithMetadata("region", "test", "owner", "orders");
        Tool second = toolWithMetadata("owner", "orders", "region", "test");
        DurableProviderEffectBinding firstBinding = new DurableProviderEffectBinding(
                REF,
                agent(CapturingModel.completed(validResponse()), first),
                Duration.ofSeconds(30));
        DurableProviderEffectBinding secondBinding = new DurableProviderEffectBinding(
                REF,
                agent(CapturingModel.completed(validResponse()), second),
                Duration.ofSeconds(30));

        assertThat(firstBinding.definition().contractDigest())
                .isEqualTo(secondBinding.definition().contractDigest());
    }

    private static Agent agent(AgentModel model, Tool tool) {
        return agent(model, tool, RunBudget.defaults());
    }

    private static Agent agent(
            AgentModel model, Tool tool, RunBudget budget) {
        return Agent.builder()
                .id("order-agent")
                .version("1.0.0")
                .instructions("Create an order only when explicitly asked.")
                .model(model)
                .tool(tool)
                .budget(budget)
                .modelOptions(Map.of(
                        "temperature", BigDecimal.ZERO,
                        "stop", List.of("END")))
                .outputSchema(new JsonOutputSchema(
                        "order_result",
                        "Final order response",
                        "{\"type\":\"object\"}"))
                .build();
    }

    private static Tool tool() {
        return toolWithMetadata();
    }

    private static Tool toolWithMetadata(String... metadata) {
        Tool.Builder builder = Tool.builder("order.create")
                .description("Creates one order")
                .inputSchema("{\"type\":\"object\"}")
                .outputSchema("{\"type\":\"object\"}")
                .effect(Effects.idempotentWrite("requestId"))
                .synchronous((invocation, context) -> ToolResult.success("unused"));
        if (metadata.length % 2 != 0) {
            throw new IllegalArgumentException("metadata must be key/value pairs");
        }
        for (int index = 0; index < metadata.length; index += 2) {
            builder.metadata(metadata[index], metadata[index + 1]);
        }
        return builder.build();
    }

    private static Map<String, Object> input() {
        return DurableProviderEffectBinding.input(
                RunId.of("run-1"),
                TurnId.of("turn-1"),
                RUN_DEADLINE,
                List.of(
                        AgentMessage.system(MessageId.of("system-1"), "System"),
                        AgentMessage.user(MessageId.of("user-1"), "Create")));
    }

    private static ModelResponse validResponse() {
        return ModelResponse.completed(
                AgentMessage.assistant(
                        MessageId.of("assistant-1"), "Done", List.of()));
    }

    private static ProcessEffectContext execution(
            ProcessEffectRef ref, Instant deadline) {
        return new ProcessEffectContext(
                new ProcessRunId("run-1"),
                "effect-1",
                ref,
                1,
                1,
                null,
                deadline,
                APPLICATION);
    }

    private static final class CapturingModel implements AgentModel {

        private final CompletionStage<ModelResponse> response;
        private ModelRequest request;
        private ModelCallContext context;

        private CapturingModel(CompletionStage<ModelResponse> response) {
            this.response = response;
        }

        private static CapturingModel completed(ModelResponse response) {
            return new CapturingModel(CompletableFuture.completedFuture(response));
        }

        @Override
        public String id() {
            return "capturing-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return new ModelCapabilities(true, true);
        }

        @Override
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            this.request = request;
            this.context = context;
            return response;
        }
    }
}
