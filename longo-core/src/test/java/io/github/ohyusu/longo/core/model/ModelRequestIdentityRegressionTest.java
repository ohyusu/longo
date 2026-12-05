package io.github.ohyusu.longo.core.model;

import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ModelRequestIdentityRegressionTest {
    @Test
    void accountingRetainsItsModelAndPolicyAuthorityAroundSharedRequestSemantics() {
        var request = ModelAttemptAccountingTest.request("same request");
        var binding = ModelRequestIdentity.digest("model-a", "policy-a", request);
        assertThat(binding).isNotEqualTo(ModelRequestIdentity.digest("model-b", "policy-a", request));
        assertThat(binding).isNotEqualTo(ModelRequestIdentity.digest("model-a", "policy-b", request));
    }

    @Test
    void closedToolHistoryCanReadAndReplayAcceptedOutcomeWithoutDispatch() throws Exception {
        var id = ToolCallId.of("call");
        var request = new ModelRequest(List.of(AgentMessage.system(MessageId.of("s"), "instructions"),
                        AgentMessage.user(MessageId.of("u"), "hello"),
                        AgentMessage.assistant(MessageId.of("a"), "",
                                List.of(ToolCall.freeForm(id, "lookup", "raw input", Map.of()))),
                        AgentMessage.tool(MessageId.of("t"), id, "found",
                                ToolResultFact.from("lookup", ToolResult.accepted(ToolResult.success("found"))),
                                Map.of())), List.of(), Map.of());
        AgentTranscript.effectiveModelContext(request.messages());
        var calls = new AtomicInteger();
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var provider = ModelAttemptAccountingTest.model(context -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(ModelAttemptAccountingTest.answer("done", "0.1"));
        });
        var accounted = ModelAttemptAccountingTest.accounted(provider, store, true, "0.2", true, 5000);
        var context = ModelAttemptAccountingTest.context("history-run", "history-turn", "1");
        var response = accounted
            .generate(request, context, ignored -> {})
            .toCompletableFuture()
            .get();
        var accepted = accounted.acceptedOutcome(request, context).orElseThrow();
        assertThat(accepted.response()).contains(response);
        var recovered = ModelAttemptAccountingTest.accounted(provider, store, true, "0.2", true, 5000);
        assertThat(recovered.acceptedOutcome(request, context)).contains(accepted);
        assertThat(recovered
            .generate(request, context, ignored -> {})
            .toCompletableFuture()
            .get()).isEqualTo(response);
        assertThat(calls).hasValue(1);
    }

    @Test
    void accountedRunnerCompletesLegalToolRound() {
        var calls = new AtomicInteger();
        var tools = new AtomicInteger();
        var secondRequest = new AtomicReference<ModelRequest>();
        AgentModel provider = new AgentModel() {
            public String id() {
                return "model";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                assertThat(context.singlePhysicalAttempt()).isTrue();
                AgentTranscript.effectiveModelContext(request.messages());
                if (calls.incrementAndGet() == 1) {
                    return CompletableFuture.completedFuture(
                            new ModelResponse(AgentMessage.assistant(MessageId.of("proposal"), "",
                                            List.of(
                                                    new ToolCall(ToolCallId.of("lookup-call"), "lookup",
                                                            "{ \"key\": 1 }", Map.of("source", "provider")))),
                                    Optional.empty(), ModelResponseStatus.COMPLETE, "tool_calls",
                                    new ModelUsage(1, 1, new BigDecimal("0.1")), Map.of()));
                }
                assertThat(request.messages())
                    .extracting(AgentMessage::role)
                    .containsExactly(MessageRole.SYSTEM, MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL);
                secondRequest.set(request);
                return CompletableFuture.completedFuture(ModelAttemptAccountingTest.answer("done", "0.1"));
            }
        };
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var accounted = ModelAttemptAccountingTest.accounted(provider, store, true, "0.2", true, 5000);
        var tool = Tool
            .builder("lookup")
            .description("Look up a value")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> {
                tools.incrementAndGet();
                return ToolResult.success("found");
            })
            .build();
        var agent = Agent
            .builder()
            .id("round-trip")
            .version("1")
            .instructions("Use lookup then answer")
            .model(accounted)
            .tool(tool)
            .build();
        try (var runner = AgentRunners.create()) {
            var result = runner.start(agent, AgentRequest.text("lookup")).await();
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("done");
            assertThat(calls).hasValue(2);
            assertThat(tools).hasValue(1);
            var accepted = store.usage(result.runId().value());
            assertThat(accepted.billingSettled()).isTrue();
            assertThat(ModelRequestIdentity.digest("model", "policy", secondRequest.get())).hasSize(64);
        }
    }
}
