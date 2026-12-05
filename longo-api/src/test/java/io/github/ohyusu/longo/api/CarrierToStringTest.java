package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.admission.FinalizationContext;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.admission.ToolAdmissionContext;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.runtime.RunFailure;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CarrierToStringTest {
    private static final String SECRET = "CF_SECRET_SENTINEL_91F3";

    @Test
    void publicCarriersDoNotRenderMessageOrArgumentBodies() {
        ToolCall call = new ToolCall(ToolCallId.of("call_1"), "lookup", "{\"secret\":\"argument-secret\"}",
                Map.of("provider-secret", "metadata-secret"));
        AgentMessage message = AgentMessage.assistant(MessageId.of("message_1"), "prompt-secret", List.of(call));

        assertThat(call.toString())
            .contains("name=lookup", "input=Json", "inputBytes=")
            .doesNotContain("argument-secret", "metadata-secret");
        assertThat(message.toString())
            .contains("contentParts=1", "toolCalls=1")
            .doesNotContain("prompt-secret", "argument-secret", "metadata-secret");
    }

    @Test
    void publicBoundaryCarriersRenderOnlyIdentityCountAndPresence() {
        AgentMessage message = AgentMessage.user(MessageId.of("message-safe-output"), SECRET);
        ModelTool modelTool = new ModelTool("lookup", SECRET, "{\"secret\":\"" + SECRET + "\"}");
        JsonOutputSchema schema = new JsonOutputSchema("answer", SECRET, "{\"const\":\"" + SECRET + "\"}");
        ModelRequest request =
                new ModelRequest(List.of(message), List.of(modelTool), Map.of("secret", SECRET), Optional.of(schema));
        ModelResponse response = new ModelResponse(AgentMessage.assistant(MessageId.of("assistant-safe-output"), SECRET,
                        List.of()), Optional.of("response-id"), ModelResponseStatus.COMPLETE, SECRET,
                ModelUsage.unreported(), Map.of("secret", SECRET));
        ToolInvocation invocation = new ToolInvocation(RunId.of("run-safe-output"), TurnId.of("turn-safe-output"),
                ToolCallId.of("call-safe-output"), "lookup",
                ToolInput.json("{\"secret\":\"" + SECRET + "\"}"),
                Map.of("secret", SECRET));
        ToolResult toolResult = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, SECRET, "",
                Map.of("secret", SECRET), Optional.of("{\"secret\":\"" + SECRET + "\"}"));
        StructuredOutput structured = new StructuredOutput("answer", "{\"secret\":\"" + SECRET + "\"}");
        AgentResult result = new AgentResult(RunId.of("run-safe-output"), RunTermination.COMPLETED, SECRET,
                Optional.of(structured), List.of(message), ModelUsage.unreported(), Instant.EPOCH, Instant.EPOCH,
                Optional.empty(), Optional.of(SECRET));
        AgentEvent event = new AgentEvent("event-safe-output", RunId.of("run-safe-output"), 1, Instant.EPOCH,
                AgentEventCodes.RUN_STARTED, Optional.empty(), Optional.empty(), Map.of("secret", SECRET));

        assertSafe(modelTool, schema, request, response, invocation, toolResult, structured, result, event,
                new RunFailure("failed", SECRET), AdmissionDecision.reject("rejected", SECRET),
                FinalizationDecision.reject("rejected", SECRET), ControlResult.rejected(SECRET));
    }

    @Test
    void admissionContextsDoNotRenderPromptsArgumentsOrMetadata() {
        Agent agent = agent();
        AgentMessage candidate = AgentMessage.assistant(MessageId.of("candidate-safe-output"), SECRET, List.of());
        ToolCall call = new ToolCall(ToolCallId.of("call-safe-output"), "lookup", "{\"secret\":\"" + SECRET + "\"}",
                Map.of("secret", SECRET));
        Tool tool = Tool
            .builder("lookup")
            .description(SECRET)
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success(SECRET))
            .build();
        FinalizationContext finalization = new FinalizationContext(RunId.of("run-safe-output"), TurnId.of(
                "turn-safe-output"), agent, candidate, List.of(candidate), ModelUsage.unreported(), Map.of("secret",
                SECRET), Instant.MAX, () -> false);
        ToolAdmissionContext admission = new ToolAdmissionContext(RunId.of("run-safe-output"), TurnId.of(
                "turn-safe-output"), agent, call, tool, Map.of("secret", SECRET), Instant.MAX, () -> false);

        assertSafe(finalization, admission, tool.spec());
    }

    private static void assertSafe(Object... carriers) {
        assertThat(carriers).allSatisfy(carrier -> assertThat(carrier.toString()).doesNotContain(SECRET));
    }

    private static Agent agent() {
        return Agent.builder().id("safe-output-agent").instructions(SECRET).model(new AgentModel() {
            @Override
            public String id() {
                return "safe-output-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> streamSink) {
                throw new AssertionError("not called");
            }
        }).build();
    }
}
