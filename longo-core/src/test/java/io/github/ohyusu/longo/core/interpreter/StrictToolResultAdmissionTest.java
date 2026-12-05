package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StrictToolResultAdmissionTest {
    @Test
    void invalidJsonAfterSuccessfulWriteIsRejectedAndStoppedWithoutChangingExecutionTruth() {
        for (String inner :
                List.of("{\"a\":1,\"a\":2}", "{\"a\":1,\"" + escaped("0061") + "\":2}", "\"" + escaped("D800") + "\"",
                        "{\"" + escaped("DC00") + "\":1}")) {
            for (boolean hasSchema : List.of(false, true)) {
                Fixture fixture = new Fixture(inner, hasSchema);
                AgentResult result = fixture.run();
                assertRejectedSuccess(result, fixture);
                assertTrue(toolMessage(result)
                    .toolResultPayload()
                    .orElseThrow()
                    .requireTextOnly()
                    .contains("strict JSON syntax contract: INVALID_JSON"));
                assertTrue(toolMessage(result).toolResultPayload().orElseThrow().structuredJson().isEmpty());
            }
        }
    }

    @Test
    void schemaLessLongNumbersAndEveryJsonRootReachTheNextActualModelRequestUnchanged() {
        for (String inner :
                List.of(" \n1e400\t ", "9".repeat(4096), "null", "true", "\"value\"", "[1e400,null,true]",
                        "{\"" + "k".repeat(9000) + "\":-0}")) {
            Fixture fixture = new Fixture(inner, false);
            AgentResult result = fixture.run();
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals("done", result.text());
            assertEquals(1, fixture.handlerCalls.get());
            assertEquals(2, fixture.requests.size());
            AgentMessage nextInput = fixture.requests
                .get(1)
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .findFirst()
                .orElseThrow();
            assertEquals(Optional.of(inner), nextInput.toolResultPayload().orElseThrow().structuredJson());
            assertEquals(Optional.of(inner), toolMessage(result).toolResultPayload().orElseThrow().structuredJson());
            assertEquals(ToolResult.Outcome.SUCCEEDED, nextInput.toolResult().orElseThrow().outcome());
            assertEquals(ToolResult.ResultAdmission.NOT_APPLICABLE, nextInput.toolResult().orElseThrow().admission());
            assertEquals(ToolResult.Disposition.CONTINUE, nextInput.toolResult().orElseThrow().disposition());
        }
    }

    @Test
    void schemaEvaluationBudgetIsSeparateFromAcceptedJsonSyntaxAndRetainsExecutionTruth() {
        Fixture fixture = new Fixture("9".repeat(4096), true);
        AgentResult result = fixture.run();
        assertRejectedSuccess(result, fixture);
        String explanation = toolMessage(result).toolResultPayload().orElseThrow().requireTextOnly();
        assertTrue(explanation.contains("exceeds the JSON Schema evaluation limits"));
        assertFalse(explanation.contains("strict JSON syntax contract"));
        Fixture healthy = new Fixture("1", true);
        AgentResult accepted = healthy.run();
        assertEquals(RunTermination.COMPLETED, accepted.termination());
        assertEquals(1, healthy.handlerCalls.get());
        assertEquals(2, healthy.requests.size());
        assertEquals(ToolResult.ResultAdmission.ACCEPTED, toolMessage(accepted)
            .toolResult()
            .orElseThrow()
            .admission());
    }

    @Test
    void invalidWriteArgumentsSkipLaterWriteButAllowReadOnlyDiagnosis() {
        assertPreflightBatch(new PreflightBatchFixture(EffectKind.WRITE), "TOOL_ARGUMENTS_INVALID",
                "TOOL_BATCH_SKIPPED_AFTER_WRITE_FAILURE", 0);
    }

    @Test
    void invalidReadArgumentsDoNotBlockLaterWrite() {
        assertPreflightBatch(new PreflightBatchFixture(EffectKind.READ_ONLY), "TOOL_ARGUMENTS_INVALID", "", 1);
    }

    @Test
    void unknownToolDoesNotInventWriteFailure() {
        assertPreflightBatch(new PreflightBatchFixture(null), "TOOL_NOT_FOUND", "", 1);
    }

    private static void assertPreflightBatch(PreflightBatchFixture fixture, String firstCode, String writeCode,
            int expectedWriteCalls) {
        AgentResult result = fixture.run();
        assertEquals(RunTermination.COMPLETED, result.termination());
        assertEquals(0, fixture.firstCalls.get());
        assertEquals(expectedWriteCalls, fixture.writeCalls.get());
        assertEquals(1, fixture.readCalls.get());
        assertEquals(2, fixture.requests.size());
        List<AgentMessage> results = fixture.requests.get(1).messages().stream()
                .filter(message -> message.role() == MessageRole.TOOL).toList();
        assertEquals(results, result.messages().stream().filter(message -> message.role() == MessageRole.TOOL).toList());
        assertEquals(List.of("invalid-first", "later-write", "diagnostic-read"),
                results.stream().map(message -> message.inResponseTo().orElseThrow().value()).toList());
        assertEquals(List.of(firstCode, writeCode, ""),
                results.stream().map(message -> message.toolResult().orElseThrow().errorCode()).toList());
        assertEquals(ToolResult.Outcome.KNOWN_FAILURE, results.get(0).toolResult().orElseThrow().outcome());
        assertEquals(expectedWriteCalls == 0 ? ToolResult.Outcome.KNOWN_FAILURE : ToolResult.Outcome.SUCCEEDED,
                results.get(1).toolResult().orElseThrow().outcome());
        assertEquals(ToolResult.Outcome.SUCCEEDED, results.get(2).toolResult().orElseThrow().outcome());
        assertEquals("READ_SUCCESS", results.get(2).toolResultPayload().orElseThrow().requireTextOnly());
        if (expectedWriteCalls != 0) {
            assertEquals("WRITE_SUCCESS", results.get(1).toolResultPayload().orElseThrow().requireTextOnly());
        }
        List<AgentEvent> toolResults = fixture.events.stream()
                .filter(event -> event.code().equals(AgentEventCodes.TOOL_FAILED)
                        || event.code().equals(AgentEventCodes.TOOL_SUCCEEDED)
                        || event.code().equals(AgentEventCodes.TOOL_RESULT_REJECTED)
                        || event.code().equals(AgentEventCodes.TOOL_OUTCOME_UNKNOWN))
                .toList();
        assertEquals(List.of("invalid-first", "later-write", "diagnostic-read"),
                toolResults.stream().map(event -> event.toolCallId().orElseThrow().value()).toList());
        assertEquals(List.of(firstCode, writeCode, ""),
                toolResults.stream().map(event -> event.attributes().get("errorCode")).toList());
        assertEquals(List.of(AgentEventCodes.TOOL_FAILED,
                        expectedWriteCalls == 0 ? AgentEventCodes.TOOL_FAILED : AgentEventCodes.TOOL_SUCCEEDED,
                        AgentEventCodes.TOOL_SUCCEEDED),
                toolResults.stream().map(AgentEvent::code).toList());
        assertEquals(expectedWriteCalls, fixture.events.stream()
                .filter(event -> event.code().equals(AgentEventCodes.TOOL_STARTED)
                        && event.toolCallId().orElseThrow().value().equals("later-write")).count());
        assertEquals(1, fixture.events.stream()
                .filter(event -> event.code().equals(AgentEventCodes.TOOL_STARTED)
                        && event.toolCallId().orElseThrow().value().equals("diagnostic-read")).count());
        assertFalse(fixture.events.stream().anyMatch(event -> event.code().equals(AgentEventCodes.TOOL_STARTED)
                && event.toolCallId().orElseThrow().value().equals("invalid-first")));
        List<AgentEvent> completed = fixture.events.stream()
                .filter(event -> event.code().equals(AgentEventCodes.RUN_COMPLETED)).toList();
        assertEquals(1, completed.size());
        assertEquals("true", completed.get(0).attributes().get("eventProjectionComplete"));
    }

    private static final class PreflightBatchFixture implements AgentModel {
        private final EffectKind firstKind;
        private final List<AgentEvent> events = new ArrayList<>();
        private final AtomicInteger firstCalls = new AtomicInteger();
        private final AtomicInteger writeCalls = new AtomicInteger();
        private final AtomicInteger readCalls = new AtomicInteger();
        private final List<ModelRequest> requests = new ArrayList<>();

        private PreflightBatchFixture(EffectKind firstKind) {
            this.firstKind = firstKind;
        }

        @Override
        public String id() {
            return "preflight-batch-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            requests.add(request);
            AgentMessage message = requests.size() == 1
                    ? AgentMessage.assistant(MessageId.of("preflight-batch"), "", List.of(
                            new ToolCall(ToolCallId.of("invalid-first"), "first", "{}"),
                            new ToolCall(ToolCallId.of("later-write"), "laterWrite", "{}"),
                            new ToolCall(ToolCallId.of("diagnostic-read"), "diagnosticRead", "{}")))
                    : AgentMessage.assistant(MessageId.of("preflight-answer"), "done", List.of());
            return CompletableFuture.completedFuture(ModelResponse.completed(message));
        }

        private AgentResult run() {
            var agent = Agent.builder().id("preflight-batch-agent").instructions("Run one tool batch").model(this)
                    .tool(Tool.builder("laterWrite").description("Dependent write").effect(EffectKind.WRITE)
                            .synchronous((invocation, context) -> {
                                writeCalls.incrementAndGet();
                                return ToolResult.success("WRITE_SUCCESS");
                            }).build())
                    .tool(Tool.builder("diagnosticRead").description("Read-only diagnosis").effect(EffectKind.READ_ONLY)
                            .synchronous((invocation, context) -> {
                                readCalls.incrementAndGet();
                                return ToolResult.success("READ_SUCCESS");
                            }).build());
            if (firstKind != null) {
                agent.tool(Tool.builder("first").description("Call with missing required arguments").effect(firstKind)
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},\"required\":[\"value\"]}")
                        .synchronous((invocation, context) -> {
                            firstCalls.incrementAndGet();
                            return ToolResult.success("must not execute");
                        }).build());
            }
            try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
                var handle = runner.start(agent.build(), AgentRequest.text("run"));
                AgentResult result = handle.result().toCompletableFuture().orTimeout(10, TimeUnit.SECONDS).join();
                CompletableFuture<Void> observed = new CompletableFuture<>();
                handle.events().subscribe(new Flow.Subscriber<AgentEvent>() {
                    @Override public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }
                    @Override public void onNext(AgentEvent event) { events.add(event); }
                    @Override public void onError(Throwable failure) { observed.completeExceptionally(failure); }
                    @Override public void onComplete() { observed.complete(null); }
                });
                observed.orTimeout(10, TimeUnit.SECONDS).join();
                return result;
            }
        }
    }

    private static void assertRejectedSuccess(AgentResult result, Fixture fixture) {
        assertEquals(RunTermination.TOOL_FAILURE, result.termination());
        assertEquals("TOOL_OUTPUT_INVALID", result.terminalFailure().orElseThrow().reasonCode());
        assertEquals(1, fixture.handlerCalls.get());
        assertEquals(1, fixture.requests.size());
        var fact = toolMessage(result).toolResult().orElseThrow();
        assertEquals(ToolResult.Outcome.SUCCEEDED, fact.outcome());
        assertEquals(ToolResult.ResultAdmission.REJECTED, fact.admission());
        assertEquals(ToolResult.Disposition.STOP, fact.disposition());
        assertEquals("", fact.errorCode());
        assertEquals("TOOL_OUTPUT_INVALID", fact.admissionCode());
    }

    private static AgentMessage toolMessage(AgentResult result) {
        List<AgentMessage> messages =
                result
            .messages()
            .stream()
            .filter(message -> message.role() == MessageRole.TOOL)
            .toList();
        assertEquals(1, messages.size());
        return messages.get(0);
    }

    private static String escaped(String digits) {
        return Character.toString(92) + "u" + digits;
    }

    private static final class Fixture implements AgentModel {
        private final AtomicInteger handlerCalls = new AtomicInteger();
        private final List<ModelRequest> requests = new ArrayList<>();
        private final String inner;
        private final boolean hasSchema;

        private Fixture(String inner, boolean hasSchema) {
            this.inner = inner;
            this.hasSchema = hasSchema;
        }

        @Override
        public String id() {
            return "strict-tool-result-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            requests.add(request);
            if (requests.size() == 1) {
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "calls"), "", List.of(new ToolCall(ToolCallId.of("call-one"), "writeResult", "{}")))));
            }
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "answer"), "done", List.of())));
        }

        private AgentResult run() {
            var builder = Tool
                .builder("writeResult")
                .description("One observed write")
                .effect(EffectKind.WRITE)
                .synchronous((invocation, context) -> {
                    handlerCalls.incrementAndGet();
                    return ToolResult.successJson(inner);
                });
            if (hasSchema) {
                builder.outputSchema("{\"type\":\"number\"}");
            }
            Agent agent = Agent
                .builder()
                .id("strict-result-agent")
                .instructions("Use one tool result")
                .model(this)
                .tool(builder.build())
                .build();
            try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
                return runner.run(agent, AgentRequest.text("run"));
            }
        }
    }
}
