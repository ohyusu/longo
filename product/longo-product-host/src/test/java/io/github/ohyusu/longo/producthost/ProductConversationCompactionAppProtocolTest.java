package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.appserver.LongoAppServer;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.core.model.InMemoryModelAttemptStore;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsageNormalizer;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class ProductConversationCompactionAppProtocolTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    @TempDir Path workspace;
    @TempDir Path runtimeRoot;

    @Test
    @Timeout(30)
    void automaticSummaryReachesTheAppProtocolAsUsageWithoutBecomingAnAssistantAnswer() throws Exception {
        Path sessions = runtimeRoot.resolve("sessions");
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                "DEEPSEEK_API_KEY", "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", sessions.toString()), workspace);
        SessionId sessionId = SessionId.of("summary-usage-protocol");
        ProductSessionStore seeded = new ProductSessionStore(sessions, workspace, configuration.modelProfile());
        seeded.prepare(sessionId);
        List<SessionEntry> history = new ArrayList<>();
        for (int turn = 0; turn < 8; turn++) {
            RunId run = RunId.of("seed-run-" + turn);
            history.add(new SessionEntry(history.size() + 1L, run,
                    AgentMessage.user(MessageId.of("seed-user-" + turn), "Earlier request: " + "修".repeat(50_000)),
                    Instant.parse("2026-08-28T00:00:00Z").plusSeconds(turn * 2L), Map.of()));
            history.add(new SessionEntry(history.size() + 1L, run,
                    AgentMessage.assistant(MessageId.of("seed-answer-" + turn),
                            "Earlier result: " + "证".repeat(50_000), List.of()),
                    Instant.parse("2026-08-28T00:00:01Z").plusSeconds(turn * 2L), Map.of()));
        }
        seeded.append(sessionId, 0, history).toCompletableFuture().join();
        ScriptedModel raw = new ScriptedModel("summary-usage-protocol")
                .enqueue(answer("summary", "Keep the original task and continue the latest request.", 17, 3, "0.02"))
                .enqueue(answer("task", "Task answer", 5, 2, "0.03"))
                .enqueue(answer("follow-up", "Follow-up answer", 4, 2, "0.01"))
                .enqueue(answer("extra-response", "Another response", 4, 2, "0.01"));
        Clock clock = Clock.systemUTC();
        var attempts = new InMemoryModelAttemptStore(clock);
        var policy = new ModelAttemptPolicy("summary-usage-protocol", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofSeconds(5), 1, Set.of());
        var accounted = new AccountedAgentModel(raw, attempts, policy,
                ignored -> new ModelAttemptCost(BigDecimal.ONE, true), clock);
        LongoAppServer server = new LongoAppServer("summary-usage-runtime",
                new LongoCodeProductHost(configuration,
                        selected -> ProductModelHandle.owned(accounted, instrument -> {
                            var assembled = accounted.decorateProvider(instrument);
                            return new ProductModelHandle.Invocation(assembled, Optional.of(assembled));
                        }, ProductProviderUsageNormalizer.totalsOnly(),
                                ProductModelFactory.builtInCapabilityProfile(selected), Optional.empty(), () -> {}),
                        ProductModelFactory::builtInCapabilityProfile, Optional.empty()));

        try (Connection connection = new Connection(server)) {
            connection.send(request("init", "initialize", JSON.writeValueAsString(Map.of(
                    "protocolVersion", "2", "clientVersion", "summary-usage-e2e", "capabilities", Map.of(
                            "assistantDeltas", true, "approvalRequests", true, "questionRequests", true,
                            "artifactRanges", true, "workspaceDiffPages", true)))));
            assertThat(connection.response("init").get("error")).isNull();
            connection.event("initialized");
            connection.send(request("start", "run/start", JSON.writeValueAsString(Map.of(
                    "prompt", JSON.readTree(promptJson("Continue after context pressure")),
                    "inputId", "summary-usage-input", "sessionId", sessionId.value(), "intent", "NORMAL",
                    "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", "DEFAULT",
                    "modelProfileId", "", "metadata", Map.of()))));
            JsonNode started = connection.response("start");
            assertThat(started.get("error")).describedAs(started.toString()).isNull();
            String runId = started.at("/result/runId").stringValue();
            JsonNode terminal = connection.terminalEvent(runId);
            assertThat(terminal.at("/params/type").stringValue()).isEqualTo("run/completed");
            assertThat(terminal.at("/params/data/eventProjectionComplete").booleanValue()).isTrue();
            assertThat(terminal.at("/params/data/usage/inputTokens").stringValue()).isEqualTo("22");
            assertThat(terminal.at("/params/data/usage/outputTokens").stringValue()).isEqualTo("5");
            assertThat(terminal.at("/params/data/logicalModelCalls").intValue()).isEqualTo(2);
            List<JsonNode> usage = connection.events.stream()
                    .filter(event -> event.at("/params/type").stringValue().equals("provider/usage")).toList();
            assertThat(usage).hasSize(2);
            assertThat(usage).allSatisfy(event -> {
                assertThat(event.at("/params/runId").stringValue()).isEqualTo(runId);
                assertThat(event.at("/params/turnId").stringValue()).isNotBlank();
                assertThat(event.at("/params/authoritative").booleanValue()).isTrue();
                assertThat(event.at("/params/data/modelCallStarted").stringValue()).isEqualTo("true");
                assertThat(event.at("/params/sequence").longValue()).isLessThan(terminal.at("/params/sequence").longValue());
            });
            assertThat(usage.stream().mapToLong(event -> Long.parseLong(event.at("/params/data/inputTokens").stringValue())).sum())
                    .isEqualTo(22);
            assertThat(connection.events.stream()
                    .filter(event -> event.at("/params/type").stringValue().equals("assistant/end"))).hasSize(1);
            assertThat(seeded.conversationCompaction(sessionId)).isPresent();
            assertThat(raw.requests()).hasSize(2);
            String capture = System.getProperty("cfa.test.usageProtocolCapture");
            if (capture != null) Files.writeString(Path.of(capture), String.join("\n", connection.frames()) + "\n");

            var checkpoint = seeded.conversationCompaction(sessionId).orElseThrow();
            connection.send(request("continue", "run/start", JSON.writeValueAsString(Map.of(
                    "prompt", JSON.readTree(promptJson("What is the next step?")),
                    "inputId", "summary-followup-input", "sessionId", sessionId.value(), "intent", "NORMAL",
                    "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", "DEFAULT",
                    "modelProfileId", "", "metadata", Map.of()))));
            JsonNode continued = connection.response("continue");
            assertThat(continued.get("error")).describedAs(continued.toString()).isNull();
            JsonNode followup = connection.terminalEvent(continued.at("/result/runId").stringValue());
            assertThat(followup.at("/params/type").stringValue()).isEqualTo("run/completed");
            assertThat(followup.at("/params/data/logicalModelCalls").intValue()).isEqualTo(1);
            assertThat(raw.requests()).hasSize(3);
            assertThat(raw.requests().get(2).messages())
                    .anyMatch(message -> message.metadata().getOrDefault("context.kind", "").equals("conversation-compaction"));
            assertThat(seeded.conversationCompaction(sessionId)).contains(checkpoint);
            connection.send(request("shutdown", "runtime/shutdown", "{}"));
            assertThat(connection.response("shutdown").get("error")).isNull();
        }
    }

    private static ModelResponse answer(String id, String text, long input, long output, String cost) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(id), text, List.of()), Optional.empty(),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(input, output, new BigDecimal(cost)), Map.of());
    }

    private static String request(String id, String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"method\":\"" + method + "\",\"params\":" + params + "}\n";
    }

    private static String promptJson(String text) {
        return "{\"version\":1,\"parts\":[{\"kind\":\"TEXT\",\"text\":\"" + text
                + "\",\"referenceType\":\"\",\"referenceId\":\"\",\"referenceLabel\":\"\","
                + "\"attributes\":{}}],\"attachments\":[],\"metadata\":{}}";
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final PipedInputStream serverInput;
        private final PipedOutputStream serverOutput = new PipedOutputStream();
        private final PipedInputStream responses;
        private final BufferedWriter requestWriter;
        private final BufferedReader responseReader;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Future<?> server;
        private final List<JsonNode> events = new ArrayList<>();
        private final List<String> frames = new ArrayList<>();

        private Connection(LongoAppServer appServer) throws IOException {
            serverInput = new PipedInputStream(requests, 1_048_576);
            responses = new PipedInputStream(serverOutput, 1_048_576);
            requestWriter = new BufferedWriter(new OutputStreamWriter(requests, StandardCharsets.UTF_8));
            responseReader = new BufferedReader(new InputStreamReader(responses, StandardCharsets.UTF_8));
            server = executor.submit(() -> {
                try {
                    appServer.serve(serverInput, serverOutput);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }

        private void send(String frame) throws IOException {
            requestWriter.write(frame);
            requestWriter.flush();
        }

        private JsonNode response(String id) throws Exception {
            for (int index = 0; index < 2_048; index++) {
                JsonNode frame = next();
                observe(frame);
                JsonNode frameId = frame.get("id");
                if (frameId != null && frameId.isString() && frameId.stringValue().equals(id)) {
                    return frame;
                }
            }
            throw new AssertionError("Response not observed: " + id);
        }

        private JsonNode event(String type) throws Exception {
            for (int index = 0; index < 4_096; index++) {
                for (JsonNode event : events) {
                    if (event.at("/params/type").stringValue().equals(type)) {
                        return event;
                    }
                }
                observe(next());
            }
            throw new AssertionError("Event not observed: " + type);
        }

        private JsonNode terminalEvent(String runId) throws Exception {
            for (int index = 0; index < 4_096; index++) {
                for (JsonNode event : events) {
                    if (!runId.equals(event.at("/params/runId").stringValue())) continue;
                    String type = event.at("/params/type").stringValue();
                    if (type.equals("run/completed") || type.equals("run/failed") || type.equals("run/cancelled")
                            || type.equals("run/unknown")) {
                        return event;
                    }
                }
                observe(next());
            }
            throw new AssertionError("Terminal event not observed");
        }

        private JsonNode next() throws Exception {
            String line = responseReader.readLine();
            if (line == null) {
                server.get(5, TimeUnit.SECONDS);
                throw new AssertionError("Protocol output closed unexpectedly");
            }
            frames.add(line);
            return JSON.readTree(line);
        }

        private void observe(JsonNode frame) {
            JsonNode method = frame.get("method");
            if (method != null && method.isString() && "run/event".equals(method.stringValue())) {
                events.add(frame);
            }
        }

        private List<String> frames() {
            return List.copyOf(frames);
        }

        @Override
        public void close() throws IOException {
            try {
                requestWriter.close();
                responses.close();
                awaitServer();
            } finally {
                serverInput.close();
                serverOutput.close();
                executor.shutdownNow();
                try {
                    if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                        throw new IOException("Protocol server executor did not terminate");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while closing test connection", interrupted);
                }
            }
        }

        private void awaitServer() throws IOException {
            try {
                server.get(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while awaiting protocol server", interrupted);
            } catch (ExecutionException | TimeoutException failure) {
                throw new IOException("Protocol server did not close cleanly", failure);
            }
        }
    }
}
