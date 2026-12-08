package io.github.ohyusu.longo.deepseek;

import tools.jackson.databind.json.JsonMapper;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.util.concurrent.atomic.AtomicBoolean;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DeepSeekChatCompletionsModelTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {400, 429, 503})
    void retainsHttpStatusAndRetryAfterWithoutWaitingForAnUnusedErrorBody(int status) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var headersSent = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Retry-After", "7");
                exchange.sendResponseHeaders(status, 0);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write("incomplete error body".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    headersSent.countDown();
                    release.await(15, TimeUnit.SECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        var model = new DeepSeekChatCompletionsModel(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "non-secret-test-key", "deepseek-v4-flash", 384_000, true,
                DeepSeekReasoningEffort.LOW, Duration.ofSeconds(20), Duration.ofSeconds(10));
        try {
            var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("status-user"), "work")),
                    List.of(), Map.of());
            var context = new ModelCallContext(RunId.of("status-run"), TurnId.of("status-turn"),
                    Instant.now().plusSeconds(20), () -> false);
            var result = model.generate(request, context, ignored -> {}).toCompletableFuture();
            assertThat(headersSent.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> result.get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        var cause = (ModelExecutionException) failure.getCause();
                        assertThat(cause.errorCode()).isEqualTo("DEEPSEEK_HTTP_" + status);
                        assertThat(cause.kind()).isEqualTo(status == 503
                                ? ModelFailureKind.UNKNOWN : ModelFailureKind.KNOWN_FAILURE);
                        assertThat(cause.retryAfter()).contains(Duration.ofSeconds(7));
                        assertThat(cause.usage()).isEqualTo(ModelUsage.unreported());
                        assertThat(cause.providerResponseId()).isEmpty();
                    });
            assertThat(release.getCount()).isOne();
        } finally {
            release.countDown();
            try {
                model.close();
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void distinguishesAuthoritativeOutcomesWithIdenticalToolContent() throws Exception {
        List<String> requestBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String stream = "data: {\"id\":\"facts-response\",\"model\":\"deepseek-v4-flash\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        });
        server.start();
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "non-secret-test-key", "deepseek-v4-flash", 4_096,
                DeepSeekReasoningEffort.LOW, Duration.ofSeconds(10));
        try {
            ToolCall call = new ToolCall(ToolCallId.of("same-call"), "inspect", "{}");
            String structured = "{ \"value\" : 42 }\n";
            for (ToolResult result : List.of(ToolResult.success("same"), ToolResult.failure("ERR", "same"),
                    ToolResult.successStructured("display", structured))) {
                AgentMessage tool = AgentMessage.tool(MessageId.of("same-tool"), call.id(), result.payload(),
                        ToolResultFact.from("inspect", result),
                        Map.of("outcome", "SUCCEEDED", "errorCode", "ignored"));
                ModelRequest request = new ModelRequest(List.of(
                        AgentMessage.user(MessageId.of("same-user"), "inspect"),
                        AgentMessage.assistantWithContinuation(MessageId.of("same-assistant"), "", List.of(call),
                                new ProviderContinuation(DeepSeekChatCompletionsModel.PROVIDER_ID,
                                        Optional.of("deepseek-v4-flash"),
                                        DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL,
                                        "private planning before the tool", Optional.of(DeepSeekChatCompletionsModel.continuationRouteFingerprint(
                                            URI.create("http://127.0.0.1:" + server.getAddress().getPort()))))), tool),
                        List.of(), Map.of());
                model.generate(request, context("facts-run", "facts-turn"), ignored -> {})
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertThat(tool.toolResultPayload()).containsSame(result.payload());
            }
            var json = JsonMapper.builder().build();
            String succeeded = json.readTree(requestBodies.get(0)).get("messages").get(2).get("content").stringValue();
            String failed = json.readTree(requestBodies.get(1)).get("messages").get(2).get("content").stringValue();
            assertThat(failed).isNotEqualTo(succeeded);
            assertThat(succeeded).contains("\"outcome\":\"SUCCEEDED\"", "\"errorCode\":\"\"").endsWith("same");
            assertThat(failed).contains("\"outcome\":\"KNOWN_FAILURE\"", "\"errorCode\":\"ERR\"").endsWith("same");
            String structuredView = json.readTree(requestBodies.get(2)).get("messages").get(2).get("content").stringValue();
            assertThat(structuredView).startsWith("[CompileFlow tool result facts v1]\n")
                .contains("\"outcome\":\"SUCCEEDED\"")
                .endsWith("\n[Tool-owned output follows]\n" + structured)
                .doesNotContain("display");
        } finally {
            model.close();
            server.stop(0);
        }
    }

    @Test
    void cancellationAfterParsedUsageRetainsKnownTokensWithoutInventingAResponse() throws Exception {
        retainsParsedUsageOnFailure(true);
    }

    @Test
    void incompleteStreamAfterParsedUsageRetainsKnownTokensWithoutInventingAResponse() throws Exception {
        retainsParsedUsageOnFailure(false);
    }

    private void retainsParsedUsageOnFailure(boolean cancel) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var release = new CountDownLatch(1);
        var parsed = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(("data: {\"id\":\"chatcmpl_partial_usage\",\"model\":\"deepseek-v4-flash\","
                        + "\"usage\":{\"prompt_tokens\":17,\"completion_tokens\":3},"
                        + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"usage-parsed-marker\"},"
                        + "\"finish_reason\":null}]}\n\n").getBytes(StandardCharsets.UTF_8));
                output.flush();
                await(release);
                output.write((cancel ? "data: [DONE]\n\n" : ": released without a completed response\n\n")
                        .getBytes(StandardCharsets.UTF_8));
            } finally { exchange.close(); }
        });
        server.start();
        var model = new DeepSeekChatCompletionsModel(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "non-secret-test-key", "deepseek-v4-flash", 384_000, true, DeepSeekReasoningEffort.LOW,
                Duration.ofSeconds(10));
        try {
            var context = new ModelCallContext(RunId.of("partial-usage-run"), TurnId.of("partial-usage-call"),
                    Instant.now().plusSeconds(10), cancelled::get);
            var result = model.generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("partial-user"), "work")),
                    List.of(), Map.of()), context, event -> {
                        if (event instanceof ModelStreamEvent.OutputTextDelta delta
                                && delta.text().equals("usage-parsed-marker")) parsed.countDown();
                    }).toCompletableFuture();
            assertThat(parsed.await(5, TimeUnit.SECONDS)).isTrue();
            cancelled.set(cancel);
            release.countDown();
            assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        var cause = (ModelExecutionException) failure.getCause();
                        assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                        assertThat(cause.errorCode()).isEqualTo(cancel ? "DEEPSEEK_CALL_OUTCOME_UNKNOWN" : "DEEPSEEK_INVALID_STREAM_RESPONSE");
                        assertThat(cause.providerResponseId()).contains("chatcmpl_partial_usage");
                        assertThat(cause.usage()).isEqualTo(ModelUsage.tokens(17, 3));
                    });
        } finally {
            release.countDown(); model.close(); server.stop(0);
        }
    }

    @Test
    void stopsAStreamThatExceedsTheCompetitorProvenIdleBoundary() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(("data: {\"id\":\"chatcmpl_idle\",\"model\":\"deepseek-v4-flash\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"working\"},"
                        + "\"finish_reason\":null}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
                output.flush();
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-flash",
                384_000, true, DeepSeekReasoningEffort.LOW, Duration.ofSeconds(5), Duration.ofMillis(80));
        try {
            CompletableFuture<ModelResponse> response = model
                .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("idle-user"), "work")), List.of(),
                        Map.of()), context("idle-run", "idle-turn"), ignored -> {})
                .toCompletableFuture();

            assertThatThrownBy(() -> response.get(2, TimeUnit.SECONDS))
                .hasCauseInstanceOf(ModelExecutionException.class)
                .satisfies(failure -> {
                    var cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.errorCode()).isEqualTo("DEEPSEEK_STREAM_IDLE_TIMEOUT");
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                    assertThat(cause.providerResponseId()).contains("chatcmpl_idle");
                });
        } finally {
            release.countDown();
            model.close();
            server.stop(0);
        }
    }

    @Test
    void fragmentsLargeProviderToolArgumentsWithoutChangingTheCommittedCall() throws Exception {
        String arguments = "{\"content\":\"" + "a".repeat(12_000) + "\"}";
        String wireArguments = arguments.replace("\\", "\\\\").replace("\"", "\\\"");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String stream = "data: {\"id\":\"chatcmpl_large_tool\",\"model\":\"deepseek-v4-pro\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{"
                    + "\"index\":0,\"id\":\"call_large\",\"type\":\"function\",\"function\":{"
                    + "\"name\":\"apply_patch\",\"arguments\":\"" + wireArguments
                    + "\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n" + "data: [DONE]\n\n";
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-pro",
                384_000, true, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10));
        List<ModelStreamEvent> events = new ArrayList<>();
        try {
            ModelResponse response = model
                .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("large-tool-user"), "write")),
                                List.of(), Map.of()), context("large-tool-run", "large-tool-turn"), events::add)
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

            assertThat(response.message().toolCalls())
                .singleElement()
                .satisfies(call -> assertThat(call.input().raw()).isEqualTo(arguments));
            List<ModelStreamEvent.ToolCallDelta> deltas = events
                .stream()
                .filter(ModelStreamEvent.ToolCallDelta.class::isInstance)
                .map(ModelStreamEvent.ToolCallDelta.class::cast)
                .toList();
            assertThat(deltas).hasSizeGreaterThan(2);
            assertThat(deltas).allSatisfy(delta -> assertThat(delta.argumentsDelta()).hasSizeLessThanOrEqualTo(8_192));
            assertThat(deltas.stream().map(ModelStreamEvent.ToolCallDelta::argumentsDelta).reduce("", String::concat))
                .isEqualTo(arguments);
        } finally {
            model.close();
            server.stop(0);
        }
    }

    @Test
    void preservesMalformedToolArgumentsForKernelValidationInsteadOfLosingTheRun() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String stream =
                    "data: {\"id\":\"chatcmpl_invalid_tool\",\"model\":\"deepseek-v4-pro\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"开始写入。\",\"tool_calls\":[{"
                    + "\"index\":0,\"id\":\"call_invalid\",\"type\":\"function\",\"function\":{"
                    + "\"name\":\"apply_patch\",\"arguments\":\"{\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                    + "data: [DONE]\n\n";
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-pro",
                384_000, true, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10));
        try {
            ModelResponse response = model
                .generate(new ModelRequest(List.of(AgentMessage.user(MessageId.of("invalid-tool-user"), "write")),
                        List.of(), Map.of()), context("invalid-tool-run", "invalid-tool-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

            assertThat(response.message().toolCalls()).hasSize(1);
            assertThat(response.message().toolCalls().get(0).input().raw()).isEqualTo("{");
            assertThat(response.message().requireTextOnly()).isEqualTo("开始写入。");
        } finally {
            model.close();
            server.stop(0);
        }
    }

    @Test
    void preservesThinkingAcrossToolResultsButDisablesItAtRecoveryBoundaries() throws Exception {
        List<String> requestBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String stream =
                    "data: {\"id\":\"chatcmpl_mode\",\"model\":\"deepseek-v4-pro\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-pro",
                384_000, true, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10));
        try {
            AgentMessage user = AgentMessage.user(MessageId.of("planning-user"), "inspect");
            ToolCall toolCall = new ToolCall(ToolCallId.of("call-list"), "list_files", "{\"path\":\".\"}");
            AgentMessage assistant = AgentMessage.assistantWithContinuation(MessageId.of("assistant-tool-call"), "",
                    List.of(toolCall),
                    new ProviderContinuation(DeepSeekChatCompletionsModel.PROVIDER_ID, Optional.of("deepseek-v4-pro"),
                            DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "private planning before the tool", Optional.of(DeepSeekChatCompletionsModel.continuationRouteFingerprint(
                                            URI.create("http://127.0.0.1:" + server.getAddress().getPort())))));
            AgentMessage tool = AgentMessage.tool(MessageId.of("tool-result"), ToolCallId.of("call-list"), "empty",
                    new ToolResultFact("list_files", ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                    Map.of());
            AgentMessage dynamicContext = AgentMessage.context(MessageId.of("dynamic-context"), "workspace context",
                    Map.of("harness.provider.id", "workspace"));
            AgentMessage recovery = AgentMessage.context(MessageId.of("recovery-boundary"), "resume safely",
                    Map.of("recovery.intent", "RECOVERY"));

            model
                .generate(new ModelRequest(List.of(user), List.of(), Map.of()), context("planning-run", "planning-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            model
                .generate(new ModelRequest(List.of(user, assistant, tool, dynamicContext), List.of(), Map.of()), context("e"
                        + "xecution-run", "execution-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            model
                .generate(new ModelRequest(List.of(recovery, user), List.of(), Map.of()), context("recovery-run",
                        "recovery-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

            assertThat(requestBodies.get(0))
                .contains("\"reasoning_effort\":\"high\"")
                .contains("\"thinking\":{\"type\":\"enabled\"}");
            assertThat(requestBodies.get(1))
                .contains("\"reasoning_effort\":\"high\"")
                .contains("\"thinking\":{\"type\":\"enabled\"}")
                .contains("\"reasoning_content\":\"private planning before the tool\"")
                .contains("\"id\":\"call-list\"")
                .contains("\"role\":\"tool\"")
                .contains("\"tool_call_id\":\"call-list\"");
            assertThat(requestBodies.get(2))
                .doesNotContain("\"reasoning_effort\"")
                .contains("\"thinking\":{\"type\":\"disabled\"}");
        } finally {
            model.close();
            server.stop(0);
        }
    }

    @Test
    void mapsAutoLowAndOffReasoningProfilesWithoutInventingIntermediateEfforts() throws Exception {
        List<String> requestBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String stream =
                    "data: {\"id\":\"chatcmpl_effort\",\"model\":\"deepseek-v4-pro\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        DeepSeekChatCompletionsModel low = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-pro",
                384_000, true, DeepSeekReasoningEffort.LOW, Duration.ofSeconds(10));
        DeepSeekChatCompletionsModel off = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-pro",
                384_000, true, DeepSeekReasoningEffort.OFF, Duration.ofSeconds(10));
        DeepSeekChatCompletionsModel automatic = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-pro",
                384_000, true, DeepSeekReasoningEffort.AUTO, Duration.ofSeconds(10));
        try {
            ModelRequest request =
                    new ModelRequest(List.of(AgentMessage.user(MessageId.of("effort-user"), "answer")), List.of(),
                            Map.of());
            low
                .generate(request, context("low-run", "low-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            off
                .generate(request, context("off-run", "off-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            automatic
                .generate(request, context("auto-run", "auto-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

            assertThat(requestBodies.get(0))
                .contains("\"reasoning_effort\":\"low\"")
                .contains("\"thinking\":{\"type\":\"enabled\"}");
            assertThat(requestBodies.get(1))
                .doesNotContain("\"reasoning_effort\"")
                .contains("\"thinking\":{\"type\":\"disabled\"}");
            assertThat(requestBodies.get(2))
                .doesNotContain("\"reasoning_effort\"")
                .contains("\"thinking\":{\"type\":\"enabled\"}");
        } finally {
            low.close();
            off.close();
            automatic.close();
            server.stop(0);
        }
    }

    @Test
    void omitsTheWireLimitForProviderAutomaticBudgetButPreservesExplicitPerRequestCaps() throws Exception {
        List<String> requestBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String stream =
                    "data: {\"id\":\"chatcmpl_auto\",\"model\":\"deepseek-v4-flash\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-flash",
                384_000, true, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10));
        try {
            AgentMessage user = AgentMessage.user(MessageId.of("auto-budget-user"), "reply");
            model
                .generate(new ModelRequest(List.of(user), List.of(), Map.of()), context("auto-budget-run",
                        "auto-budget-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            model
                .generate(new ModelRequest(List.of(user), List.of(), Map.of("maxTokens", 128)), context("explicit-"
                        + "budget-run", "explicit-budget-turn"), ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);

            assertThat(requestBodies).hasSize(2);
            assertThat(requestBodies.get(0)).doesNotContain("\"max_tokens\"");
            assertThat(requestBodies.get(1)).contains("\"max_tokens\":128");
        } finally {
            model.close();
            server.stop(0);
        }
    }

    @Test
    void rejectsCredentialBearingCleartextRemoteEndpoints() {
        assertThatThrownBy(() -> new DeepSeekChatCompletionsModel(URI.create("http://api.deepseek.com"),
                "non-secret-test-key", "deepseek-reasoner", 4_096, DeepSeekReasoningEffort.MAX, Duration.ofSeconds(1)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("DeepSeek base URL requires HTTPS; HTTP is allowed only for literal loopback tests");

        assertThatThrownBy(() -> new DeepSeekChatCompletionsModel(URI.create("file:///tmp/deepseek"),
                "non-secret-test-key", "deepseek-reasoner", 4_096, DeepSeekReasoningEffort.MAX, Duration.ofSeconds(1)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsResourceContentBeforeProviderDispatch() {
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create("http://127.0.0.1:1"),
                "non-secret-test-key", "deepseek-reasoner", 4_096, DeepSeekReasoningEffort.MAX, Duration.ofSeconds(1));
        AgentMessage message = AgentMessage.user(MessageId.of("resource"),
                List.of(MessageContent.resource(ResourceDescriptor.embedded("image/png", new byte[] {1}))));
        ModelCallContext context =
                new ModelCallContext(RunId.of("run_1"), TurnId.of("turn_1"), Instant.now().plusSeconds(5), () -> false);
        try {
            assertThatThrownBy(() -> model
                .generate(new ModelRequest(List.of(message), List.of(), Map.of()), context, ignored -> {})
                .toCompletableFuture()
                .join())
                .hasRootCauseMessage("Message contains non-text content");
        } finally {
            model.close();
        }
    }

    @Test
    void ownsTypedReasoningIdentityAndLifecycleOutsideTheProductHost() {
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create("https://api.deepseek.com"),
                "non-secret-test-key", "deepseek-reasoner", 4_096, DeepSeekReasoningEffort.MAX, Duration.ofSeconds(30));
        try {
            assertThat(model.id()).isEqualTo("deepseek:deepseek-reasoner:thinking-max");
            assertThat(model.capabilities().toolCalling()).isTrue();
            assertThat(DeepSeekChatCompletionsModel.PROVIDER_ID).isEqualTo("deepseek");
            assertThat(DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL).isEqualTo("deepseek.reasoning-content/1");
        } finally {
            model.close();
        }

        model.close();
    }

    @Test
    void emitsOnlyOpaqueReasoningLifecycleInsteadOfProviderReasoningText() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String prefix =
                    "{\"id\":\"chatcmpl_status\",\"model\":\"deepseek-v4-flash\",\"choices\":";
            String stream = "data: " + prefix
                    + "[{\"index\":0,\"delta\":{\"reasoning_content\":\"先检查现有结构。然后选择最小改动。\"},\"finish_reason\":null}]}\n\n"
                    + "data: " + prefix
                    + "[{\"index\":0,\"delta\":{\"content\":\"完成\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(stream.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-flash",
                4_096, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10));
        List<ModelStreamEvent> events = new ArrayList<>();
        try {
            ModelRequest request =
                    new ModelRequest(List.of(AgentMessage.user(MessageId.of("user_status"), "reply")), List.of(),
                            Map.of());
            assertThat(model
                .generate(request, context("run_status", "turn_status"), events::add)
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS)
                .message()
                .requireTextOnly())
                .isEqualTo("完成");
            assertThat(events).contains(new ModelStreamEvent.ProviderEvent("deepseek.reasoning.started", Map.of()));
            assertThat(events.toString())
                .doesNotContain("先检查现有结构")
                .doesNotContain("然后选择最小改动")
                .doesNotContain("deepseek.reasoning.status");
        } finally {
            model.close();
            server.stop(0);
        }
    }

    @Test
    void oneLongStreamDoesNotHeadOfLineBlockAnotherCall() throws Exception {
        CountDownLatch firstStreamStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstStream = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        var executor = Executors.newCachedThreadPool();
        HttpServer server = null;
        DeepSeekChatCompletionsModel model = null;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/chat/completions", exchange -> respond(exchange, requests.incrementAndGet(),
                    firstStreamStarted, releaseFirstStream));
            server.start();
            model = new DeepSeekChatCompletionsModel(URI.create(
                            "http://127.0.0.1:" + server.getAddress().getPort()), "non-secret-test-key", "deepseek-v4-flash",
                    4_096, DeepSeekReasoningEffort.HIGH, Duration.ofSeconds(10));
            ModelRequest request =
                    new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "reply")), List.of(), Map.of());
            CompletableFuture<ModelResponse> first =
                    model
                .generate(request, context("run_first", "turn_first"), ignored -> {})
                .toCompletableFuture();
            assertThat(firstStreamStarted.await(5, TimeUnit.SECONDS)).isTrue();

            CompletableFuture<ModelResponse> second =
                    model
                .generate(request, context("run_second", "turn_second"), ignored -> {})
                .toCompletableFuture();
            assertThat(second.get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("second");
            assertThat(first).isNotDone();

            releaseFirstStream.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("first");
        } finally {
            releaseFirstStream.countDown();
            try {
                if (model != null) {
                    model.close();
                }
            } finally {
                try {
                    if (server != null) {
                        server.stop(0);
                    }
                } finally {
                    executor.shutdownNow();
                    assertThat(executor.awaitTermination(5, TimeUnit.SECONDS))
                        .as("loopback HTTP executor terminated")
                        .isTrue();
                }
            }
        }
    }

    private static ModelCallContext context(String run, String turn) {
        return new ModelCallContext(RunId.of(run), TurnId.of(turn), Instant.now().plusSeconds(10), () -> false);
    }

    private static void respond(HttpExchange exchange, int index, CountDownLatch firstStreamStarted,
            CountDownLatch releaseFirstStream) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream output = exchange.getResponseBody()) {
            if (index == 1) {
                firstStreamStarted.countDown();
                await(releaseFirstStream);
            }
            String text = index == 1 ? "first" : "second";
            String id = "chatcmpl_concurrent_" + index;
            String prefix = "{\"id\":\"" + id + "\",\"model\":\"deepseek-v4-flash\",\"choices\":";
            String stream = "data: " + prefix + "[{\"index\":0,\"delta\":{\"content\":\"" + text
                    + "\"},\"finish_reason\":\"stop\"}]}\n\n" + "data: " + prefix
                    + "[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}\n\n" + "data: [DONE]\n\n";
            output.write(stream.getBytes(StandardCharsets.UTF_8));
        } finally {
            exchange.close();
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IOException("test stream release timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("test stream interrupted", interrupted);
        }
    }
}
