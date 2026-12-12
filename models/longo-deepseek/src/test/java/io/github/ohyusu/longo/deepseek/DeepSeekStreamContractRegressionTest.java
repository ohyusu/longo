package io.github.ohyusu.longo.deepseek;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.ModelUsage;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class DeepSeekStreamContractRegressionTest {
    private static final String MODEL = "deepseek-v4-pro";
    private static final String RESPONSE_ID = "chatcmpl_stream_contract";
    private static final String DONE = "data: [DONE]\n\n";
    private static final long WAIT_SECONDS = 5;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ModelTool TOOL =
            new ModelTool("lookup", "Look up a local fixture", "{\"type\":\"object\",\"properties\":{}}");

    @Test
    void explicitRefusalIsNotAUsableAnswerOrAnExecutableToolCall() throws Exception {
        var call = Map.of("index", 0, "id", "call", "type", "function",
                "function", Map.of("name", "lookup", "arguments", "{}"));
        for (boolean tool : List.of(false, true)) {
            String stream = chunk(Map.of("refusal", "declined"), null, null)
                    + chunk(tool ? Map.of("tool_calls", List.of(call)) : Map.of(),
                            tool ? "tool_calls" : "stop", usage(9, 1)) + DONE;
            try (var fixture = new Fixture(stream)) {
                var response = await(fixture.generate(request(), new CopyOnWriteArrayList<>()));
                assertThat(response.status()).isEqualTo(ModelResponseStatus.REJECTED);
                assertThat(response.providerResponseId()).contains(RESPONSE_ID);
                assertThat(response.usage().inputTokens()).isEqualTo(9);
                assertThat(response.message().toolCalls()).hasSize(tool ? 1 : 0);
            }
        }
    }

    @Test
    void wireToolSchemaPreservesExactDecimalConstraints() throws Exception {
        try (var fixture = new Fixture(chunk(Map.of("content", "ok"), "stop", null) + DONE)) {
            var tool = new ModelTool("lookup", "exact",
                    "{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"number\",\"maximum\":0.99999999999999999}}}");
            await(fixture.generate(new ModelRequest(request().messages(), List.of(tool), Map.of()),
                    new CopyOnWriteArrayList<>()));
            assertThat(fixture.requestBodies.poll(5, TimeUnit.SECONDS)).contains("\"maximum\":0.99999999999999999");
        }
    }

    @Test
    void ordinaryAssistantReasoningSurvivesTwoToolEnabledTurnsWithoutPublicExposure() throws Exception {
        String reasoning = "opaque-private-plan: 第一轮\n\"retain exactly\"";
        String firstStream = chunk(Map.of("reasoning_content", reasoning), null, null)
                + chunk(Map.of("content", "answer one"), "stop", usage(17, 3)) + DONE;
        String secondStream =
                chunk(RESPONSE_ID + "-next", Map.of("content", "answer two"), "stop", usage(19, 4)) + DONE;
        List<ModelStreamEvent> events = new CopyOnWriteArrayList<>();
        try (Fixture fixture = new Fixture(firstStream, secondStream)) {
            AgentMessage firstUser = AgentMessage.user(MessageId.of("first-user"), "first question");
            ModelResponse first = await(fixture.generate(request(List.of(firstUser)), events));
            ModelResponse second = await(fixture.generate(
                    request(List.of(firstUser, first.message(),
                            AgentMessage.user(MessageId.of("next-user"), "next question"))),
                    events));
            JsonNode firstWire = fixture.takeRequest();
            JsonNode secondWire = fixture.takeRequest();

            assertThat(first.message().toolCalls()).isEmpty();
            assertThat(first.message().requireTextOnly()).isEqualTo("answer one");
            assertThat(second.message().requireTextOnly()).isEqualTo("answer two");
            assertThat(firstWire.path("tools").size()).isEqualTo(1);
            assertThat(secondWire.path("tools").size()).isEqualTo(1);
            assertThat(firstWire.path("thinking").path("type").asString()).isEqualTo("enabled");
            assertThat(first.message().providerContinuation()).contains(new ProviderContinuation(
                    DeepSeekChatCompletionsModel.PROVIDER_ID, Optional.of(MODEL),
                    DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, reasoning,
                    Optional.of(DeepSeekChatCompletionsModel.continuationRouteFingerprint(
                            URI.create("http://127.0.0.1:" + fixture.server.getAddress().getPort())))));
            assertThat(secondWire.path("messages").get(1).path("role").asString()).isEqualTo("assistant");
            assertThat(secondWire.path("messages").get(1).path("reasoning_content").asString()).isEqualTo(reasoning);
            assertThat(events.toString()).doesNotContain(reasoning).doesNotContain("opaque-private-plan");
            assertThat(fixture.requestCount()).isEqualTo(2);
        }
    }

    @Test
    void repeatedProviderIdCreatesDistinctTurnsAlongsideLegacyAssistantHistory() throws Exception {
        String stream = chunk(Map.of("content", "reply"), "stop", null) + DONE;
        AgentMessage previousUser = AgentMessage.user(MessageId.of("legacy-user"), "earlier question");
        AgentMessage legacy = AgentMessage.assistant(MessageId.of(RESPONSE_ID), "earlier reply", List.of());
        AgentMessage currentUser = AgentMessage.user(MessageId.of("current-user"), "follow up");
        ModelRequest request = request(List.of(previousUser, legacy, currentUser));
        try (Fixture fixture = new Fixture(stream, stream)) {
            ModelResponse first = await(fixture.generate(request, new CopyOnWriteArrayList<>()));
            ModelResponse second = await(fixture.generate(request(List.of(previousUser, legacy, currentUser,
                    first.message(), AgentMessage.user(MessageId.of("next-user"), "continue"))),
                    new CopyOnWriteArrayList<>()));
            assertThat(first.providerResponseId()).contains(RESPONSE_ID);
            assertThat(second.providerResponseId()).contains(RESPONSE_ID);
            assertThat(List.of(legacy.id(), first.message().id(), second.message().id())).doesNotHaveDuplicates();
            assertThat(fixture.takeRequest().path("messages").get(1).path("content").asString())
                    .isEqualTo("earlier reply");
        }
    }

    @Test
    void messageIdentityFollowsTheOwningRunAndTurnWhenProvidersRenumberResponses() throws Exception {
        ModelCallContext first = context("run", "turn");
        try (Fixture fixture = new Fixture(
                chunk("provider-1", Map.of("content", "reply"), "stop", null) + DONE,
                chunk("provider-2", Map.of("content", "reply"), "stop", null) + DONE,
                chunk("provider-1", Map.of("content", "reply"), "stop", null) + DONE)) {
            ModelResponse accepted = fixture.reply(first);
            ModelResponse redelivered = fixture.reply(context("run", "turn"));
            ModelResponse otherRun = fixture.reply(context("other-run", "turn"));
            assertThat(redelivered.message().id()).isEqualTo(accepted.message().id());
            assertThat(redelivered.providerResponseId()).contains("provider-2");
            assertThat(otherRun.message().id()).isNotEqualTo(accepted.message().id());
            assertThat(otherRun.providerResponseId()).contains("provider-1");
        }
    }

    @Test
    void accountedPhysicalAttemptsRetainTheirAssignedOccurrence() throws Exception {
        String stream = chunk(Map.of("content", "reply"), "stop", null) + DONE;
        ModelCallContext logical = context("run", "turn");
        try (Fixture fixture = new Fixture(stream, stream, stream)) {
            ModelResponse first = fixture.reply(logical.physicalAttempt(1, logical.deadline()));
            ModelResponse replay = fixture.reply(logical.physicalAttempt(1, logical.deadline().plusSeconds(1)));
            ModelResponse next = fixture.reply(logical.physicalAttempt(2, logical.deadline()));
            assertThat(first.message().id()).isEqualTo(replay.message().id()).isNotEqualTo(next.message().id());
            assertThat(next.providerResponseId()).isEqualTo(first.providerResponseId());
        }
    }

    @Test
    void framedIdentityPreservesComponentBoundariesAndExactUtf16() throws Exception {
        String stream = chunk(Map.of("content", "reply"), "stop", null) + DONE;
        try (Fixture fixture = new Fixture(stream, stream, stream, stream)) {
            assertThat(List.of(fixture.reply(context("scope", "a:b")).message().id(),
                    fixture.reply(context("scope:a", "b")).message().id(),
                    fixture.reply(context("scope", "a\ud800")).message().id(),
                    fixture.reply(context("scope", "a\ud801")).message().id())).doesNotHaveDuplicates();
        }
    }

    @Test
    void changedIdWithinOneStreamRetainsTheFirstProviderIdAndRejectsTheResponse() throws Exception {
        String stream = chunk(Map.of("content", "first"), null, null)
                + chunk("different-id", Map.of("content", "last"), "stop", null) + DONE;
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure = invalidStream(fixture.generate(request(), new CopyOnWriteArrayList<>()));
            assertThat(failure.providerResponseId()).contains(RESPONSE_ID);
        }
    }

    @Test
    void sameModelOnDifferentEndpointOrLegacyUnscopedStateCannotReplayReasoning() throws Exception {
        String stream = chunk(Map.of("reasoning_content", "PRIVATE_ROUTE_A"), null, null)
                + chunk(Map.of("content", "answer"), "stop", usage(17, 3)) + DONE;
        try (Fixture source = new Fixture(stream); Fixture target = new Fixture(stream)) {
            assertThat(source.model.executionScope()).isNotEqualTo(target.model.executionScope());
            try (var reconstructed = new DeepSeekChatCompletionsModel(
                    URI.create("http://127.0.0.1:" + source.server.getAddress().getPort()), "fixture-key",
                    MODEL, 4_096, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10))) {
                assertThat(reconstructed.executionScope()).isEqualTo(source.model.executionScope());
            }
            AgentMessage saved = await(source.generate(request(), new CopyOnWriteArrayList<>())).message();
            var continuation = saved.providerContinuation().orElseThrow();
            assertThat(continuation.routeFingerprint()).contains(
                    DeepSeekChatCompletionsModel.continuationRouteFingerprint(
                            URI.create("http://127.0.0.1:" + source.server.getAddress().getPort())));
            AgentMessage next = AgentMessage.user(MessageId.of("next"), "next");
            ModelExecutionException mismatch = failure(target.generate(request(List.of(saved, next)),
                    new CopyOnWriteArrayList<>()));
            assertThat(mismatch.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
            assertThat(target.requestCount()).isZero();
            var legacy = AgentMessage.assistantWithContinuation(saved.id(), saved.requireTextOnly(), List.of(),
                    new ProviderContinuation(continuation.providerId(), continuation.modelId(),
                            continuation.protocol(), continuation.payload()));
            assertThat(failure(target.generate(request(List.of(legacy, next)), new CopyOnWriteArrayList<>()))
                    .kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
            assertThat(target.requestCount()).isZero();
        }
    }

    @Test
    void ordinaryAssistantForeignProviderContinuationIsRejectedBeforeDispatch() throws Exception {
        rejectsForeignContinuation("different-provider", MODEL);
    }

    @Test
    void ordinaryAssistantForeignModelContinuationIsRejectedBeforeDispatch() throws Exception {
        rejectsForeignContinuation(DeepSeekChatCompletionsModel.PROVIDER_ID, "different-model");
    }

    @Test
    void textAfterTerminalChoiceIsRejectedWithoutEmittingTheLateText() throws Exception {
        String stream = chunk(Map.of("content", "before"), "stop", usage(17, 3))
                + chunk(Map.of("content", "after"), null, null) + DONE;
        List<ModelStreamEvent> events = new CopyOnWriteArrayList<>();
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure = invalidStream(fixture.generate(request(), events));
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(events.stream()
                    .filter(ModelStreamEvent.OutputTextDelta.class::isInstance)
                    .map(ModelStreamEvent.OutputTextDelta.class::cast)
                    .map(ModelStreamEvent.OutputTextDelta::text)
                    .toList()).containsExactly("before");
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    @Test
    void toolArgumentsAfterTerminalChoiceCannotBecomeAnAuthoritativeCall() throws Exception {
        Map<String, Object> firstCall = Map.of("index", 0, "id", "call-late", "type", "function",
                "function", Map.of("name", "lookup", "arguments", "{"));
        Map<String, Object> lateCall =
                Map.of("index", 0, "function", Map.of("arguments", "\"path\":\"late\"}"));
        String stream = chunk(Map.of("tool_calls", List.of(firstCall)), "tool_calls", usage(17, 3))
                + chunk(Map.of("tool_calls", List.of(lateCall)), null, null) + DONE;
        List<ModelStreamEvent> events = new CopyOnWriteArrayList<>();
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure = invalidStream(fixture.generate(request(), events));
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            List<ModelStreamEvent.ToolCallDelta> calls = events.stream()
                    .filter(ModelStreamEvent.ToolCallDelta.class::isInstance)
                    .map(ModelStreamEvent.ToolCallDelta.class::cast)
                    .toList();
            assertThat(calls).extracting(ModelStreamEvent.ToolCallDelta::argumentsDelta).containsExactly("{");
            assertThat(calls).noneMatch(ModelStreamEvent.ToolCallDelta::complete);
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    @Test
    void conflictingUsageFailsWithoutReplacingPreviouslyReportedTokens() throws Exception {
        String stream = chunk(Map.of("content", "known usage"), null, usage(17, 3))
                + chunk(Map.of(), "stop", usage(0, 0)) + DONE;
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure =
                    invalidStream(fixture.generate(request(), new CopyOnWriteArrayList<>()));
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    @Test
    void invalidUsageExtensionCannotOverwritePreviouslyReportedTokens() throws Exception {
        Map<String, Object> invalidUsage = new LinkedHashMap<>(usage(0, 0));
        invalidUsage.put("completion_tokens_details", "not-an-object");
        String stream = chunk(Map.of("content", "known usage"), null, usage(17, 3))
                + chunk(Map.of(), "stop", invalidUsage) + DONE;
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure =
                    invalidStream(fixture.generate(request(), new CopyOnWriteArrayList<>()));
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    @Test
    void oneLeadingUtf8BomIsAcceptedWhileAnInteriorBomIsPreserved() throws Exception {
        String visible = "left\uFEFFright";
        String stream = "\uFEFF" + chunk(Map.of("content", visible), "stop", usage(17, 3)) + DONE;
        assertThat(stream).contains(visible);
        List<ModelStreamEvent> events = new CopyOnWriteArrayList<>();
        try (Fixture fixture = new Fixture(stream)) {
            ModelResponse response = await(fixture.generate(request(), events));
            assertThat(response.status()).isEqualTo(ModelResponseStatus.COMPLETE);
            assertThat(response.providerResponseId()).contains(RESPONSE_ID);
            assertThat(response.message().requireTextOnly()).isEqualTo(visible);
            assertThat(response.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(events).contains(new ModelStreamEvent.OutputTextDelta(visible));
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    @Test
    void doneMarkerWithoutAnyTerminatingNewlineIsNotACompleteSseEvent() throws Exception {
        rejectsUnterminatedDone("");
    }

    @Test
    void doneMarkerWithOnlyOneNewlineIsNotACompleteSseEvent() throws Exception {
        rejectsUnterminatedDone("\n");
    }

    @Test
    void terminalChunkMayCarryItsLastDeltaAndAnIdenticalUsageOnlyTailRemainsCompatible() throws Exception {
        String stream = chunk(Map.of("content", "before"), null, null)
                + chunk(Map.of("content", "-last"), "stop", usage(17, 3))
                + event(RESPONSE_ID, List.of(), usage(17, 3)) + DONE;
        List<ModelStreamEvent> events = new CopyOnWriteArrayList<>();
        try (Fixture fixture = new Fixture(stream)) {
            ModelResponse response = await(fixture.generate(request(), events));
            assertThat(response.status()).isEqualTo(ModelResponseStatus.COMPLETE);
            assertThat(response.finishReason()).isEqualTo("stop");
            assertThat(response.providerResponseId()).contains(RESPONSE_ID);
            assertThat(response.message().requireTextOnly()).isEqualTo("before-last");
            assertThat(response.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(events.stream()
                    .filter(ModelStreamEvent.OutputTextDelta.class::isInstance)
                    .map(ModelStreamEvent.OutputTextDelta.class::cast)
                    .map(ModelStreamEvent.OutputTextDelta::text)
                    .toList()).containsExactly("before", "-last");
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    @Test
    void emptyStopRetainsSubsequentUsageWithoutProducingAnAssistantResponse() throws Exception {
        String stream = chunk(Map.of("role", "assistant", "content", ""), "stop", null)
                + event(RESPONSE_ID, List.of(), Map.of("prompt_tokens", 5294, "completion_tokens", 52, "total_tokens", 5346))
                + DONE;
        List<ModelStreamEvent> events = new CopyOnWriteArrayList<>();
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure = invalidStream(fixture.generate(request(), events));
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(5294, 52));
            assertThat(events).noneMatch(event -> event instanceof ModelStreamEvent.OutputTextDelta
                    || event instanceof ModelStreamEvent.ToolCallDelta);
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    private static void rejectsForeignContinuation(String provider, String continuationModel) throws Exception {
        String stream = chunk(Map.of("content", "would be accepted"), "stop", usage(17, 3)) + DONE;
        AgentMessage history = AgentMessage.assistantWithContinuation(MessageId.of("foreign-assistant"),
                "previous answer", List.of(), new ProviderContinuation(provider, Optional.of(continuationModel),
                        DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "opaque foreign state"));
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure = failure(fixture.generate(
                    request(List.of(AgentMessage.user(MessageId.of("old-user"), "old question"), history,
                            AgentMessage.user(MessageId.of("new-user"), "new question"))),
                    new CopyOnWriteArrayList<>()));
            assertThat(failure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
            assertThat(failure.errorCode()).isEqualTo("DEEPSEEK_INVALID_REQUEST");
            assertThat(failure.providerResponseId()).isEmpty();
            assertThat(failure.usage()).isEqualTo(ModelUsage.unreported());
            assertThat(fixture.requestCount()).isZero();
        }
    }

    private static void rejectsUnterminatedDone(String trailingNewline) throws Exception {
        String stream = chunk(Map.of("content", "complete choice"), "stop", usage(17, 3))
                + "data: [DONE]" + trailingNewline;
        try (Fixture fixture = new Fixture(stream)) {
            ModelExecutionException failure =
                    invalidStream(fixture.generate(request(), new CopyOnWriteArrayList<>()));
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(fixture.requestCount()).isEqualTo(1);
        }
    }

    private static ModelCallContext context(String run, String turn) {
        return new ModelCallContext(RunId.of(run), TurnId.of(turn), Instant.now().plusSeconds(10), () -> false);
    }

    private static ModelRequest request() {
        return request(List.of(AgentMessage.user(MessageId.of("contract-user"), "reply")));
    }

    private static ModelRequest request(List<AgentMessage> messages) {
        return new ModelRequest(messages, List.of(TOOL), Map.of());
    }

    private static ModelResponse await(CompletableFuture<ModelResponse> result) throws Exception {
        return result.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static ModelExecutionException failure(CompletableFuture<ModelResponse> result) {
        ExecutionException failed =
                assertThrows(ExecutionException.class, () -> result.get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(failed.getCause()).isInstanceOf(ModelExecutionException.class);
        return (ModelExecutionException) failed.getCause();
    }

    private static ModelExecutionException invalidStream(CompletableFuture<ModelResponse> result) {
        ModelExecutionException failure = failure(result);
        assertThat(failure.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
        assertThat(failure.errorCode()).isEqualTo("DEEPSEEK_INVALID_STREAM_RESPONSE");
        assertThat(failure.providerResponseId()).contains(RESPONSE_ID);
        return failure;
    }

    private static Map<String, Object> usage(long input, long output) {
        return Map.of("prompt_tokens", input, "completion_tokens", output, "total_tokens", input + output,
                "prompt_cache_hit_tokens", 0, "prompt_cache_miss_tokens", input,
                "completion_tokens_details", Map.of("reasoning_tokens", 0));
    }

    private static String chunk(Map<String, Object> delta, String finishReason, Map<String, Object> reportedUsage)
            throws Exception {
        return chunk(RESPONSE_ID, delta, finishReason, reportedUsage);
    }

    private static String chunk(String responseId, Map<String, Object> delta, String finishReason,
            Map<String, Object> reportedUsage) throws Exception {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);
        return event(responseId, List.of(choice), reportedUsage);
    }

    private static String event(String responseId, List<Map<String, Object>> choices, Map<String, Object> reportedUsage)
            throws Exception {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", responseId);
        value.put("object", "chat.completion.chunk");
        value.put("created", 1_760_000_000L);
        value.put("model", MODEL);
        value.put("choices", choices);
        value.put("usage", reportedUsage);
        return "data: " + JSON.writeValueAsString(value) + "\n\n";
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor;
        private final DeepSeekChatCompletionsModel model;
        private final List<String> responses;
        private final ArrayBlockingQueue<String> requestBodies = new ArrayBlockingQueue<>(4);
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicInteger calls = new AtomicInteger();

        private Fixture(String... responseStreams) throws IOException {
            responses = List.of(responseStreams);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = Executors.newFixedThreadPool(2);
            DeepSeekChatCompletionsModel created = null;
            try {
                server.setExecutor(executor);
                server.createContext("/chat/completions", this::respond);
                created = new DeepSeekChatCompletionsModel(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key",
                        MODEL, 4_096, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10));
                server.start();
            } catch (RuntimeException | Error failure) {
                try {
                    if (created != null) {
                        created.close();
                    }
                } finally {
                    server.stop(0);
                    executor.shutdownNow();
                }
                throw failure;
            }
            model = created;
        }

        private CompletableFuture<ModelResponse> generate(ModelRequest request, List<ModelStreamEvent> events) {
            ModelCallContext context = new ModelCallContext(RunId.of("stream-contract-run"),
                    TurnId.of("stream-contract-call-" + calls.incrementAndGet()),
                    Instant.now().plusSeconds(10), () -> false);
            return model.generate(request, context, events::add).toCompletableFuture();
        }

        private ModelResponse reply(ModelCallContext context) throws Exception {
            return await(model.generate(request(), context, event -> {}).toCompletableFuture());
        }

        private JsonNode takeRequest() throws InterruptedException {
            String body = requestBodies.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(body).as("captured loopback request").isNotNull();
            return JSON.readTree(body);
        }

        private int requestCount() {
            return requests.get();
        }

        private void respond(HttpExchange exchange) throws IOException {
            try {
                int index = requests.getAndIncrement();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!requestBodies.offer(body)) {
                    throw new IOException("Unexpected number of loopback requests");
                }
                if (index >= responses.size()) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                byte[] response = responses.get(index).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            } finally {
                exchange.close();
            }
        }

        @Override
        public void close() throws InterruptedException {
            try {
                model.close();
            } finally {
                server.stop(0);
                executor.shutdownNow();
                assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("loopback HTTP executor terminated")
                        .isTrue();
            }
        }
    }
}
