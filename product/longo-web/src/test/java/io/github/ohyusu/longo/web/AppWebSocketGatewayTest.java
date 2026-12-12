package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import io.github.ohyusu.longo.appserver.LongoAppServer;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.InteractiveTerminalService;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.governance.policy.ToolPolicyAdmissionGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.eclipse.jetty.websocket.api.Session;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Clock;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.ServiceConfigurationError;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppWebSocketGatewayTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    @TempDir
    Path temporary;

    @Test
    void terminalCursorReadsDoNotConsumeTheJavaMutationIdentityLedger() throws Exception {
        var terminals = new CursorTerminalService();
        var host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("No task admission expected");
            }

            @Override
            public Optional<InteractiveTerminalService> interactiveTerminals() {
                return Optional.of(terminals);
            }
        };
        try (var server = new LongoWebServer(() -> new LongoAppServer("cursor-test", host))) {
            URI root = server.start();
            var browser =
                    HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            authenticate(browser, server);
            var inbox = new SocketInbox();
            var socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            inbox.next();
            socket.sendText(appFrame(initializeRequest()), true).join();
            inbox.payloadUntil("\"type\":\"initialized\"");
            for (int index = 0; index < 4_200; index++) {
                String id = "read_" + index;
                String request = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", "terminal/read",
                        "params", Map.of("terminalId", "pty-test", "cursor", terminals.cursor, "maxCharacters", 64)));
                socket.sendText(appFrame(id, request), true).join();
                JsonNode response = JSON.readTree(inbox.payloadUntil("\"id\":\"" + id + "\"").payload());
                assertThat(response.has("error")).isFalse();
            }
            String close = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "close", "method", "terminal/close",
                    "params", Map.of("terminalId", "pty-test")));
            socket.sendText(appFrame("close", close), true).join();
            assertThat(JSON
                .readTree(inbox.payloadUntil("\"id\":\"close\"").payload())
                .path("result")
                .path("closed")
                .booleanValue())
                .isTrue();
            String shutdown = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "stop", "method",
                    "runtime/shutdown", "params", Map.of()));
            socket.sendText(appFrame("stop", shutdown), true).join();
            assertThat(JSON.readTree(inbox.payloadUntil("\"id\":\"stop\"").payload()).has("result")).isTrue();
            assertThat(terminals.reads).isEqualTo(4_200);
        }
    }

    private static final class CursorTerminalService implements InteractiveTerminalService {
        int reads;
        long cursor;
        boolean active = true;

        private AppProtocol.TerminalSnapshot snapshot() {
            return new AppProtocol.TerminalSnapshot("pty-test", "session-test", "shell",
                    active ? AppProtocol.TerminalStatus.RUNNING : AppProtocol.TerminalStatus.EXITED, cursor,
                    active ? -1 : 0);
        }

        @Override
        public boolean hasActive() {
            return active;
        }

        @Override
        public AppProtocol.TerminalReadResult read(AppProtocol.TerminalReadParams params) {
            String output = ++reads % 2 == 0 ? "x" : "";
            cursor += output.length();
            return new AppProtocol.TerminalReadResult(snapshot(), output, cursor, false);
        }

        @Override
        public AppProtocol.TerminalListResult list(AppProtocol.TerminalListParams params) {
            return new AppProtocol.TerminalListResult(List.of(snapshot()));
        }

        @Override
        public AppProtocol.TerminalOpenResult open(AppProtocol.TerminalOpenParams params) {
            return new AppProtocol.TerminalOpenResult(snapshot(), "", 0, false);
        }

        @Override
        public AppProtocol.TerminalWriteResult write(AppProtocol.TerminalWriteParams params) {
            return new AppProtocol.TerminalWriteResult(params.terminalId(), true);
        }

        @Override
        public AppProtocol.TerminalResizeResult resize(AppProtocol.TerminalResizeParams params) {
            return new AppProtocol.TerminalResizeResult(params.terminalId(), params.columns(), params.rows(), true);
        }

        @Override
        public AppProtocol.TerminalCloseResult close(AppProtocol.TerminalCloseParams params) {
            active = false;
            return new AppProtocol.TerminalCloseResult(params.terminalId(), true);
        }

        @Override
        public void close() {
            active = false;
        }
    }

    @Test
    void idleShutdownWaitsForOriginalProtocolResourcesBeforeAcknowledging() throws Exception {
        StreamingGateModel model = new StreamingGateModel();
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (LongoWebServer server =
                new LongoWebServer(() -> new LongoAppServer("closing-idle-test", request -> {
            CodeTask delegate = streamingTask(model, temporary);
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    return delegate.service();
                }

                @Override
                public void close() {
                    closing.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Original task cleanup was not released");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    delegate.close();
                }
            };
        }))) {
            URI root = server.start();
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            authenticate(browser, server);
            SocketInbox inbox = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            inbox.next();
            socket.sendText(appFrame(initializeRequest()), true).join();
            inbox.payloadUntil("\"type\":\"initialized\"");
            socket.sendText(appFrame("start", runStartRequest()), true).join();
            inbox.payloadUntil("before-disconnect");
            model.finishWhileRendererIsDisconnected();
            inbox.payloadUntil("\"type\":\"run/completed\"");
            HttpRequest shutdown = HttpRequest
                .newBuilder(root.resolve("/_shutdown-if-idle"))
                .timeout(Duration.ofSeconds(8))
                .header("Origin", origin(root))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            HttpRequest status = HttpRequest
                .newBuilder(root.resolve("/_idle-shutdown-status"))
                .header("Origin", origin(root))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            assertThat(browser.send(status, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
            var shutdownResponse = browser.sendAsync(shutdown, HttpResponse.BodyHandlers.discarding());
            try {
                assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(shutdownResponse.isDone()).isFalse();
                assertThat(browser.send(status, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(202);
            } finally {
                release.countDown();
            }
            assertThat(shutdownResponse.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(204);
            assertThat(browser.send(status, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
            assertThat(inbox.awaitClose()).isEqualTo(WebSocket.NORMAL_CLOSURE);
        } finally {
            release.countDown();
        }
    }

    @Test
    void idleShutdownRequiresTheExactAuthenticatedOrigin() throws Exception {
        try (LongoWebServer server = testServer()) {
            URI root = server.start();
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            HttpRequest shutdown = HttpRequest
                .newBuilder(root.resolve("/_shutdown-if-idle"))
                .header("Origin", origin(root))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            assertThat(browser.send(shutdown, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            authenticate(browser, server);
            HttpRequest foreign = HttpRequest
                .newBuilder(root.resolve("/_shutdown-if-idle"))
                .header("Origin", "https://untrusted.example")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            assertThat(browser.send(foreign, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
            HttpRequest noOrigin =
                    HttpRequest
                .newBuilder(root.resolve("/_shutdown-if-idle"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            assertThat(browser.send(noOrigin, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
            assertThat(browser.send(shutdown, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
            SocketInbox ended = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), ended);
            socket.sendText(hello("", null, ""), true).join();
            assertThat(ended.awaitClose()).isEqualTo(WebSocket.NORMAL_CLOSURE);
        }
    }

    @Test
    void idleShutdownRejectsInFlightAdmissionAndActiveWorkWithoutCancellingIt() throws Exception {
        StreamingGateModel model = new StreamingGateModel();
        CountDownLatch admitting = new CountDownLatch(1);
        CountDownLatch releaseAdmission = new CountDownLatch(1);
        try (LongoWebServer server =
                new LongoWebServer(() -> new LongoAppServer("idle-stop-test", request -> {
            admitting.countDown();
            try {
                if (!releaseAdmission.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Admission timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return streamingTask(model, temporary);
        }))) {
            URI root = server.start();
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            authenticate(browser, server);
            HttpRequest shutdown = HttpRequest
                .newBuilder(root.resolve("/_shutdown-if-idle"))
                .timeout(Duration.ofSeconds(3))
                .header("Origin", origin(root))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            SocketInbox inbox = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            inbox.next();
            socket.sendText(appFrame(initializeRequest()), true).join();
            inbox.payloadUntil("\"type\":\"initialized\"");
            socket.sendText(appFrame("start", runStartRequest()), true).join();
            try {
                assertThat(admitting.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(browser.send(shutdown, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
            } finally {
                releaseAdmission.countDown();
            }
            inbox.payloadUntil("before-disconnect");
            assertThat(browser.send(shutdown, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(409);
            assertThat(model.response.isDone()).isFalse();
            model.finishWhileRendererIsDisconnected();
            inbox.payloadUntil("\"type\":\"run/completed\"");
            assertThat(browser.send(shutdown, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
            assertThat(inbox.awaitClose()).isEqualTo(WebSocket.NORMAL_CLOSURE);
            assertThat(model.response.isCancelled()).isFalse();
        }
    }

    @Test
    void drainsShutdownResponseAndDoesNotRecreateAnEndedProtocol() throws Exception {
        AtomicInteger created = new AtomicInteger();
        AtomicReference<Throwable> reported = new AtomicReference<>();
        try (LongoWebServer server = new LongoWebServer(() -> {
            created.incrementAndGet();
            return unsupportedServer();
        }, reported::set)) {
            URI root = server.start();
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            authenticate(browser, server);
            SocketInbox inbox = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            assertThat(inbox.next().get("type").stringValue()).isEqualTo("server_hello");
            socket.sendText(appFrame(initializeRequest()), true).join();
            inbox.payloadUntil("\"type\":\"initialized\"");
            socket
                .sendText(appFrame("shutdown",
                                """
                    {"jsonrpc":"2.0","id":"shutdown","method":"runtime/shutdown","params":{}}
                    """.strip()),
                        true)
                .join();
            SequencedPayload response = inbox.payloadUntil("\"id\":\"shutdown\"");
            assertThat(JSON.readTree(response.payload()).get("result").get("accepted").booleanValue()).isTrue();
            assertThat(inbox.awaitClose()).isEqualTo(WebSocket.NORMAL_CLOSURE);
            assertThat(inbox.messages).isEmpty();
            // Neither an exact reconnect nor a fresh renderer may resurrect
            // the protocol after its owner has explicitly shut it down.
            for (Long cursor : new Long[] {response.sequence(), null, 0L}) {
                SocketInbox replacement = new SocketInbox();
                WebSocket next = connect(browser, root, origin(root), replacement);
                next.sendText(hello(server.epoch(), cursor, ""), true).join();
                assertThat(replacement.awaitClose()).isEqualTo(WebSocket.NORMAL_CLOSURE);
                assertThat(replacement.messages).isEmpty();
            }
            assertThat(created).hasValue(1);
            assertThat(reported.get()).isNull();
        }
    }

    @Test
    void authenticatesBridgesExistingAppProtocolAndReplaysFromCursor() throws Exception {
        try (LongoWebServer server = testServer()) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();
            authenticate(browser, server);

            SocketInbox first = new SocketInbox();
            WebSocket firstSocket = connect(browser, root, origin(root), first);
            firstSocket.sendText(hello("", null, ""), true).join();
            assertThat(first.next().get("type").stringValue()).isEqualTo("server_hello");
            firstSocket.sendText(appFrame(initializeRequest()), true).join();
            JsonNode firstFrame = first.next();
            assertThat(firstFrame.get("type").stringValue()).isEqualTo("client_ack");
            assertThat(firstFrame.get("seq").longValue()).isEqualTo(1);
            firstSocket.abort();

            SocketInbox resumed = new SocketInbox();
            WebSocket resumedSocket = connect(browser, root, origin(root), resumed);
            resumedSocket.sendText(hello(server.epoch(), 0L, ""), true).join();
            assertThat(resumed.next().get("type").stringValue()).isEqualTo("server_hello");
            JsonNode replayedAck = resumed.next();
            JsonNode replayedResponse = resumed.next();
            JsonNode replayedInitialized = resumed.next();
            assertThat(replayedAck.get("seq").longValue()).isEqualTo(1);
            assertThat(replayedAck.get("clientFrameId").stringValue()).isEqualTo("init");
            assertThat(replayedResponse.get("seq").longValue()).isEqualTo(2);
            assertThat(replayedInitialized.get("seq").longValue()).isEqualTo(3);
            assertThat(replayedResponse.get("targetClientFrameId").stringValue()).isEqualTo("init");
            assertThat(replayedInitialized.get("targetClientFrameId")).isNull();
            assertThat(replayedResponse.get("payload").stringValue())
                .contains("\"id\":\"init\"")
                .contains("\"runtimeVersion\":\"web-test\"");
            assertThat(replayedInitialized.get("payload").stringValue()).contains("\"type\":\"initialized\"");
            resumedSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void rejectsApplicationFramesBeforeHelloAndReplacesThePreviousLocalController() throws Exception {
        try (LongoWebServer server = testServer()) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();
            authenticate(browser, server);

            SocketInbox uninitialized = new SocketInbox();
            WebSocket uninitializedSocket = connect(browser, root, origin(root), uninitialized);
            uninitializedSocket.sendText(appFrame(initializeRequest()), true).join();
            assertThat(uninitialized.awaitClose()).isEqualTo(4_003);

            SocketInbox first = new SocketInbox();
            WebSocket firstSocket = connect(browser, root, origin(root), first);
            firstSocket.sendText(hello("", null, ""), true).join();
            assertThat(first.next().get("type").stringValue()).isEqualTo("server_hello");

            SocketInbox replacement = new SocketInbox();
            WebSocket replacementSocket = connect(browser, root, origin(root), replacement);
            replacementSocket.sendText(hello(server.epoch(), 0L, ""), true).join();
            assertThat(replacement.next().get("type").stringValue()).isEqualTo("server_hello");
            assertThat(first.awaitClose()).isEqualTo(4_010);

            replacementSocket.sendText(appFrame(initializeRequest()), true).join();
            assertThat(replacement.payloadUntil("\"type\":\"initialized\"").sequence()).isPositive();
            replacementSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void rendererDisconnectDuringTextDoesNotOwnTheRunAndReplaysItsTerminalTail() throws Exception {
        StreamingGateModel model = new StreamingGateModel();
        try (LongoWebServer server = new LongoWebServer(() -> new LongoAppServer("di"
                + "sconnect-stream-runtime", approvals -> streamingTask(model, temporary)))) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();
            authenticate(browser, server);

            SocketInbox first = new SocketInbox();
            WebSocket firstSocket = connect(browser, root, origin(root), first);
            firstSocket.sendText(hello("", null, ""), true).join();
            assertThat(first.next().get("type").stringValue()).isEqualTo("server_hello");
            firstSocket.sendText(appFrame("init", initializeRequest()), true).join();
            SequencedPayload firstPayload = first.payloadUntil("\"type\":\"initialized\"");

            firstSocket.sendText(appFrame("start", runStartRequest()), true).join();
            SequencedPayload beforeDisconnect = first.payloadUntil("before-disconnect");
            assertThat(model.awaitEntered()).isTrue();
            assertThat(beforeDisconnect.sequence()).isGreaterThan(firstPayload.sequence());
            firstSocket.abort();

            model.finishWhileRendererIsDisconnected();

            SocketInbox resumed = new SocketInbox();
            WebSocket resumedSocket = connect(browser, root, origin(root), resumed);
            resumedSocket.sendText(hello(server.epoch(), beforeDisconnect.sequence(), ""), true).join();
            assertThat(resumed.next().get("type").stringValue()).isEqualTo("server_hello");
            SequencedPayload offlineDelta = resumed.payloadUntil("while-disconnected");
            SequencedPayload terminal = resumed.payloadUntil("\"type\":\"run/completed\"");

            assertThat(offlineDelta.sequence()).isGreaterThan(beforeDisconnect.sequence());
            assertThat(terminal.sequence()).isGreaterThanOrEqualTo(offlineDelta.sequence());
            assertThat(model.wasCancelled()).isFalse();
            resumedSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void rendererDisconnectDuringToolExecutionReplaysOneSettledOperationAndTerminal() throws Exception {
        Files.writeString(temporary.resolve("Target.java"), "final class Target {}\n");
        ToolGateModel model = new ToolGateModel();
        try (LongoWebServer server = new LongoWebServer(() -> new LongoAppServer("di"
                + "sconnect-tool-runtime", approvals -> streamingTask(model, temporary)))) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();
            authenticate(browser, server);

            SocketInbox first = new SocketInbox();
            WebSocket firstSocket = connect(browser, root, origin(root), first);
            firstSocket.sendText(hello("", null, ""), true).join();
            assertThat(first.next().get("type").stringValue()).isEqualTo("server_hello");
            firstSocket.sendText(appFrame("init", initializeRequest()), true).join();
            first.payloadUntil("\"type\":\"initialized\"");
            firstSocket.sendText(appFrame("start", runStartRequest()), true).join();
            SequencedPayload beforeDisconnect = first.payloadUntil("before-tool-disconnect");
            assertThat(model.awaitFirstTurn()).isTrue();
            firstSocket.abort();

            model.releaseReadToolCall();
            assertThat(model.awaitSecondTurn()).isTrue();

            SocketInbox resumed = new SocketInbox();
            WebSocket resumedSocket = connect(browser, root, origin(root), resumed);
            resumedSocket.sendText(hello(server.epoch(), beforeDisconnect.sequence(), ""), true).join();
            assertThat(resumed.next().get("type").stringValue()).isEqualTo("server_hello");
            SequencedPayload started = resumed.payloadUntil("\"type\":\"tool/started\"");
            SequencedPayload finished = resumed.payloadUntil("\"type\":\"tool/finished\"");
            SequencedPayload terminal = resumed.payloadUntil("\"type\":\"run/completed\"");

            assertThat(started.sequence()).isGreaterThan(beforeDisconnect.sequence());
            assertThat(finished.sequence()).isGreaterThan(started.sequence());
            assertThat(terminal.sequence()).isGreaterThan(finished.sequence());
            assertThat(model.turns()).isEqualTo(2);
            resumedSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void approvalRequestedWhileDisconnectedRemainsPendingUntilTheReconnectedRendererDecides() throws Exception {
        Path source = temporary.resolve("Approval.java");
        Files.writeString(source, "final class Approval { int value() { return 1; } }\n");
        String original = Files.readString(source);
        String patchArguments = JSON.writeValueAsString(Map.of("files",
                List.of(Map.of("path", "Approval.java", "expectedSha256", sha256(Files.readAllBytes(source)),
                        "replacements", List.of(Map.of("oldText", "return 1", "newText", "return 2"))))));
        ApprovalGateModel model = new ApprovalGateModel(patchArguments);
        try (LongoWebServer server = new LongoWebServer(() -> new LongoAppServer("di"
                + "sconnect-approval-runtime", request -> approvalTask(model, temporary, request.approvals())))) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();
            authenticate(browser, server);

            SocketInbox first = new SocketInbox();
            WebSocket firstSocket = connect(browser, root, origin(root), first);
            firstSocket.sendText(hello("", null, ""), true).join();
            assertThat(first.next().get("type").stringValue()).isEqualTo("server_hello");
            firstSocket.sendText(appFrame("init", initializeRequest()), true).join();
            first.payloadUntil("\"type\":\"initialized\"");
            firstSocket.sendText(appFrame("start", runStartRequest()), true).join();
            SequencedPayload beforeDisconnect = first.payloadUntil("before-approval-disconnect");
            assertThat(model.awaitFirstTurn()).isTrue();
            firstSocket.abort();

            model.releasePatchCall();

            SocketInbox resumed = new SocketInbox();
            WebSocket resumedSocket = connect(browser, root, origin(root), resumed);
            resumedSocket.sendText(hello(server.epoch(), beforeDisconnect.sequence(), ""), true).join();
            assertThat(resumed.next().get("type").stringValue()).isEqualTo("server_hello");
            SequencedPayload requested = resumed.payloadUntil("\"type\":\"approval/requested\"");
            JsonNode approvalEvent = JSON.readTree(requested.payload());
            String approvalId = approvalEvent.get("params").get("data").get("approvalId").stringValue();
            assertThat(Files.readString(source)).isEqualTo(original);

            String decision = "{\"jsonrpc\":\"2.0\",\"id\":\"approve\","
                    + "\"method\":\"approval/respond\",\"params\":{\"approvalId\":\"" + approvalId
                    + "\",\"outcome\":\"APPROVED\",\"scope\":\"ONCE\","
                    + "\"actor\":\"reconnected-user\",\"reason\":\"Reviewed exact offline request\"}}";
            resumedSocket.sendText(appFrame("approve", decision), true).join();
            resumed.payloadUntil("\"id\":\"approve\"");
            SequencedPayload resolved = resumed.payloadUntil("\"type\":\"approval/resolved\"");
            SequencedPayload finished = resumed.payloadUntil("\"type\":\"tool/finished\"");
            SequencedPayload terminal = resumed.payloadUntil("\"type\":\"run/completed\"");
            JsonNode terminalEvent = JSON.readTree(terminal.payload());

            assertThat(resolved.sequence()).isGreaterThan(requested.sequence());
            assertThat(finished.sequence()).isGreaterThan(resolved.sequence());
            assertThat(terminal.sequence()).isGreaterThan(finished.sequence());
            assertThat(terminalEvent.get("params").get("data").get("reasonCode").stringValue())
                .isEqualTo("code.verification-required");
            assertThat(terminalEvent.get("params").get("data").get("status").stringValue()).isEqualTo("PARTIAL");
            assertThat(terminalEvent.get("params").get("data").get("runtimeTermination").stringValue()).isEqualTo(
                    "COMPLETED");
            assertThat(Files.readString(source)).contains("return 2");
            assertThat(model.turns()).isEqualTo(2);
            resumedSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void immediateApprovalFollowsTheRunStartResponseAndStartedEvent() throws Exception {
        Path source = temporary.resolve("ImmediateApproval.java");
        Files.writeString(source, "final class ImmediateApproval { int value() { return 1; } }\n");
        String patchArguments = JSON.writeValueAsString(Map.of("files",
                List.of(Map.of("path", "ImmediateApproval.java", "expectedSha256", sha256(Files.readAllBytes(source)),
                        "replacements", List.of(Map.of("oldText", "return 1", "newText", "return 2"))))));
        ApprovalGateModel model = new ApprovalGateModel(patchArguments);
        model.releasePatchCall();
        try (LongoWebServer server = new LongoWebServer(() -> new LongoAppServer("im"
                + "mediate-approval-runtime", request -> approvalTask(model, temporary, request.approvals())))) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();
            authenticate(browser, server);

            SocketInbox inbox = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            assertThat(inbox.next().get("type").stringValue()).isEqualTo("server_hello");
            socket.sendText(appFrame("init", initializeRequest()), true).join();
            inbox.payloadUntil("\"type\":\"initialized\"");
            socket.sendText(appFrame("start", runStartRequest()), true).join();

            SequencedPayload response = inbox.payloadUntil("\"id\":\"start\"");
            SequencedPayload started = inbox.payloadUntil("\"type\":\"run/started\"");
            SequencedPayload approval = inbox.payloadUntil("\"type\":\"approval/requested\"");

            assertThat(started.sequence()).isGreaterThan(response.sequence());
            assertThat(approval.sequence()).isGreaterThan(started.sequence());
            assertThat(Files.readString(source)).contains("return 1");
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void rejectsHostileAndLegacyDesktopOriginsAndProtocolCredentials() throws Exception {
        try (LongoWebServer server = testServer()) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();
            authenticate(browser, server);
            assertThatThrownBy(() -> connect(browser, root, "https://attacker.example", new SocketInbox()))
                .isInstanceOf(CompletionException.class);
            SocketInbox credentialInProtocol = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), credentialInProtocol);
            socket.sendText(hello(server.epoch(), null, "Z".repeat(43)), true).join();
            assertThat(credentialInProtocol.awaitClose()).isEqualTo(4_003);
        }

        try (LongoWebServer server = testServer()) {
            URI root = server.start();
            assertThatThrownBy(() -> connect(HttpClient.newHttpClient(), root, "compileflow-app://renderer",
                    new SocketInbox()))
                .isInstanceOf(CompletionException.class);
        }
    }

    @Test
    void restartedJavaHostRejectsTheOldEpochThenAdmitsAReinitializedClient() throws Exception {
        String oldEpoch;
        long oldCursor;
        try (LongoWebServer first = testServer()) {
            URI root = first.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();
            authenticate(browser, first);
            SocketInbox inbox = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            assertThat(inbox.next().get("type").stringValue()).isEqualTo("server_hello");
            socket.sendText(appFrame(initializeRequest()), true).join();
            oldCursor = inbox.payloadUntil("\"type\":\"initialized\"").sequence();
            oldEpoch = first.epoch();
            socket.abort();
        }

        try (LongoWebServer restarted = testServer()) {
            URI root = restarted.start();
            assertThat(restarted.epoch()).isNotEqualTo(oldEpoch);
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();
            authenticate(browser, restarted);

            SocketInbox stale = new SocketInbox();
            WebSocket staleSocket = connect(browser, root, origin(root), stale);
            staleSocket.sendText(hello(oldEpoch, oldCursor, ""), true).join();
            JsonNode resync = stale.next();
            assertThat(resync.get("type").stringValue()).isEqualTo("resync_snapshot");
            assertThat(resync.get("epoch").stringValue()).isEqualTo(restarted.epoch());
            assertThat(resync.get("reason").stringValue()).isEqualTo("epoch_changed");
            assertThat(resync.get("resumeCursor").longValue()).isZero();
            assertThat(stale.awaitClose()).isEqualTo(4_009);

            SocketInbox rebuilt = new SocketInbox();
            WebSocket rebuiltSocket = connect(browser, root, origin(root), rebuilt);
            rebuiltSocket.sendText(hello(restarted.epoch(), 0L, ""), true).join();
            JsonNode serverHello = rebuilt.next();
            assertThat(serverHello.get("type").stringValue()).isEqualTo("server_hello");
            assertThat(serverHello.get("nextSeq").longValue()).isEqualTo(1);
            rebuiltSocket.sendText(appFrame(initializeRequest()), true).join();
            assertThat(rebuilt.payloadUntil("\"type\":\"initialized\"").sequence()).isEqualTo(3);
            rebuiltSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void freshAheadAndExpiredCursorsPreserveActiveExecutionAndRequestIdentity() throws Exception {
        for (String reason : List.of("cursor_required", "cursor_ahead", "cursor_expired")) {
            StreamingGateModel model = new StreamingGateModel();
            AtomicInteger created = new AtomicInteger();
            try (LongoWebServer server = new LongoWebServer(() -> {
                created.incrementAndGet();
                return new LongoAppServer("replay-resync-test", ignored -> streamingTask(model, temporary));
            })) {
                URI root = server.start();
                CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
                HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();
                authenticate(browser, server);

                SocketInbox initial = new SocketInbox();
                WebSocket initialSocket = connect(browser, root, origin(root), initial);
                initialSocket.sendText(hello("", null, ""), true).join();
                assertThat(initial.next().get("type").stringValue()).isEqualTo("server_hello");
                initialSocket.sendText(appFrame(initializeRequest()), true).join();
                assertThat(initial.payloadUntil("\"type\":\"initialized\"").sequence()).isEqualTo(3);
                String startRequest = runStartRequest();
                initialSocket.sendText(appFrame("start", startRequest), true).join();
                long disconnectCursor = initial.payloadUntil("before-disconnect").sequence();
                // A new tab can arrive while the original renderer is still connected.
                if (!reason.equals("cursor_required")) {
                    initialSocket.abort();
                }
                if (reason.equals("cursor_expired")) {
                    // Model replay expiry without generating thousands of requests.
                    Field gatewayField = LongoWebServer.class
                        .getDeclaredField("websocket");
                    gatewayField.setAccessible(true);
                    Object gateway = gatewayField.get(server);
                    Field replayField = AppWebSocketGateway.class.getDeclaredField("replay");
                    replayField.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    ArrayDeque<Object> replay = (ArrayDeque<Object>) replayField.get(gateway);
                    replay.clear();
                }

                Long requestedCursor = reason.equals("cursor_required")
                        ? null
                        : reason.equals("cursor_ahead") ? Long.valueOf(9_999) : Long.valueOf(0);
                SocketInbox stale = new SocketInbox();
                WebSocket staleSocket = connect(browser, root, origin(root), stale);
                staleSocket.sendText(hello(server.epoch(), requestedCursor, ""), true).join();
                JsonNode resync = stale.next();
                assertThat(resync.get("type").stringValue()).isEqualTo("resync_snapshot");
                assertThat(resync.get("reason").stringValue()).isEqualTo(reason);
                assertThat(resync.get("resumeCursor").longValue()).isEqualTo(disconnectCursor);
                assertThat(stale.awaitClose()).isEqualTo(4_009);

                SocketInbox recovered = new SocketInbox();
                WebSocket recoveredSocket = connect(browser, root, origin(root), recovered);
                recoveredSocket.sendText(hello(server.epoch(), disconnectCursor, ""), true).join();
                assertThat(recovered.next().get("type").stringValue()).isEqualTo("server_hello");
                // The same Java authority replays its original response without a second Run.
                recoveredSocket.sendText(appFrame("start", startRequest), true).join();
                assertThat(recovered.next().get("type").stringValue()).isEqualTo("client_ack");
                assertThat(recovered.payloadUntil("\"id\":\"start\"").payload()).contains("\"result\"");
                recoveredSocket
                    .sendText(appFrame("list",
                                    "{\"jsonrpc\":\"2.0\",\"id\":\"list\",\"method\":\"runtime/list\",\"params\":{}}"),
                            true)
                    .join();
                assertThat(recovered.next().get("type").stringValue()).isEqualTo("client_ack");
                String listedRuntime = recovered.payloadUntil("\"id\":\"list\"").payload();
                assertThat(listedRuntime).contains("\"lifecycle\":\"RUNNING\"");
                assertThat(created).hasValue(1);
                assertThat(model.wasCancelled()).isFalse();
                model.finishWhileRendererIsDisconnected();
                assertThat(recovered.payloadUntil("\"type\":\"run/completed\"").payload()).contains("run/completed");
                recoveredSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
            }
        }
    }

    @Test
    void cumulativeAuthorityObservationsPreserveActiveExecutionAndOriginalRequestIdentity() throws Exception {
        StreamingGateModel model = new StreamingGateModel();
        AtomicInteger created = new AtomicInteger();
        AtomicInteger opened = new AtomicInteger();
        try (LongoWebServer server = new LongoWebServer(() -> {
            created.incrementAndGet();
            return new LongoAppServer("observation-history-test", request -> {
                opened.incrementAndGet();
                return streamingTask(model, temporary);
            });
        })) {
            URI root = server.start();
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            authenticate(browser, server);
            SocketInbox inbox = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            assertThat(inbox.next().get("type").stringValue()).isEqualTo("server_hello");
            socket.sendText(appFrame(initializeRequest()), true).join();
            inbox.payloadUntil("\"type\":\"initialized\"");
            String startRequest = runStartRequest();
            socket.sendText(appFrame("start", startRequest), true).join();
            String startResponse = inbox.payloadUntil("\"id\":\"start\"").payload();
            inbox.payloadUntil("before-disconnect");
            long cursor = 0;
            // Session authority discovery is an observation even in Local mode.
            // Its cumulative count cannot retire this Host or cancel its active Run.
            for (int index = 0; index < 4_200; index++) {
                String id = "observe_" + index;
                String request = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id,
                        "method", "session/authority", "params", Map.of()));
                socket.sendText(appFrame(id, request), true).join();
                SequencedPayload observed = inbox.payloadUntil("\"id\":\"" + id + "\"");
                assertThat(JSON.readTree(observed.payload()).has("error")).isFalse();
                cursor = observed.sequence();
            }
            assertThat(model.response.isDone()).isFalse();
            assertThat(created).hasValue(1);
            socket.abort();

            SocketInbox resumed = new SocketInbox();
            WebSocket resumedSocket = connect(browser, root, origin(root), resumed);
            resumedSocket.sendText(hello(server.epoch(), cursor, ""), true).join();
            assertThat(resumed.next().get("type").stringValue()).isEqualTo("server_hello");
            // Reuse the same initialized authority and its original legacy response ledger.
            resumedSocket.sendText(appFrame("start", startRequest), true).join();
            assertThat(resumed.payloadUntil("\"id\":\"start\"").payload()).isEqualTo(startResponse);
            String conflicting = startRequest.replace("msg-disconnect-stream", "msg-conflicting");
            resumedSocket.sendText(appFrame("start", conflicting), true).join();
            JsonNode conflictingResponse = JSON.readTree(resumed.payloadUntil("\"id\":\"start\"").payload());
            assertThat(conflictingResponse.path("error").path("code").intValue()).isEqualTo(-32600);
            assertThat(conflictingResponse.path("error").path("data").path("reasonCode").stringValue())
                    .isEqualTo("protocol.request-id-reused");
            String list = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", "list",
                    "method", "runtime/list", "params", Map.of()));
            resumedSocket.sendText(appFrame("list", list), true).join();
            assertThat(resumed.payloadUntil("\"id\":\"list\"").payload()).contains("\"lifecycle\":\"RUNNING\"");
            assertThat(created).hasValue(1);
            assertThat(opened).hasValue(1);
            assertThat(model.wasCancelled()).isFalse();
            model.finishWhileRendererIsDisconnected();
            resumed.payloadUntil("\"type\":\"run/completed\"");
            resumedSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    @Test
    void containsProductHostDiscoveryFailureWithoutResurrectingTheSameEpoch() throws Exception {
        AtomicReference<Throwable> reported = new AtomicReference<>();
        AtomicInteger discoveries = new AtomicInteger();
        ServiceConfigurationError discoveryFailure = new ServiceConfigurationError("Product Host unavailable");
        try (LongoWebServer server = new LongoWebServer(() -> {
            discoveries.incrementAndGet();
            throw discoveryFailure;
        }, reported::set)) {
            URI root = server.start();
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser =
                    HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();
            authenticate(browser, server);

            SocketInbox inbox = new SocketInbox();
            WebSocket socket = connect(browser, root, origin(root), inbox);
            socket.sendText(hello("", null, ""), true).join();
            assertThat(inbox.next().get("type").stringValue()).isEqualTo("server_hello");
            socket.sendText(appFrame(initializeRequest()), true).join();

            JsonNode fault = inbox.next();
            assertThat(fault.get("type").stringValue()).isEqualTo("host_fault");
            assertThat(fault.get("reason").stringValue()).isEqualTo("java_app_protocol_unavailable");
            JsonNode resync = inbox.next();
            assertThat(resync.get("type").stringValue()).isEqualTo("resync_snapshot");
            assertThat(resync.get("reason").stringValue()).isEqualTo("java_app_protocol_unavailable");
            assertThat(inbox.awaitClose()).isEqualTo(4_009);
            assertThat(reported.get()).isSameAs(discoveryFailure);
            for (Long cursor : new Long[] {resync.get("seq").longValue(), null, 0L}) {
                SocketInbox replacement = new SocketInbox();
                WebSocket replacementSocket = connect(browser, root, origin(root), replacement);
                replacementSocket.sendText(hello(server.epoch(), cursor, ""), true).join();
                assertThat(replacement.awaitClose()).isEqualTo(WebSocket.NORMAL_CLOSURE);
                assertThat(replacement.messages).isEmpty();
            }
            assertThat(discoveries).hasValue(1);
        }
    }

    @Test
    void closedHandshakeCannotReplaceTheLiveController() throws Exception {
        AtomicInteger controllerCloseCode = new AtomicInteger();
        AtomicInteger expiredCloseCode = new AtomicInteger();
        java.util.function.Function<AtomicInteger, Session> session = closeCode ->
                (Session) Proxy.newProxyInstance(Session.class.getClassLoader(), new Class<?>[] {Session.class},
                        (proxy, method, arguments) -> {
                            if (method.getName().equals("close") && arguments != null && arguments.length == 3) {
                                closeCode.set(((Number) arguments[0]).intValue());
                                return null;
                            }
                            if (method.getReturnType().equals(boolean.class)) {
                                return false;
                            }
                            if (method.getReturnType().equals(long.class)) {
                                return 0L;
                            }
                            return null;
                        });
        try (BrowserSecurity security = new BrowserSecurity();
                AppWebSocketGateway gateway =
                        new AppWebSocketGateway(security, AppWebSocketGatewayTest::unsupportedServer, ignored -> {})) {
            Class<?> connectionType = Class.forName(AppWebSocketGateway.class.getName() + "$Connection");
            Constructor<?> constructor =
                    connectionType.getDeclaredConstructor(AppWebSocketGateway.class, String.class, Session.class);
            constructor.setAccessible(true);
            Object controller = constructor.newInstance(gateway, "live-controller", session.apply(controllerCloseCode));
            Object expired = constructor.newInstance(gateway, "expired-handshake", session.apply(expiredCloseCode));
            Method acceptHello =
                    AppWebSocketGateway.class.getDeclaredMethod("hello", connectionType, WebSocketEnvelopeCodec.ClientHello.class);
            acceptHello.setAccessible(true);
            Method close = connectionType.getDeclaredMethod("close", int.class, String.class);
            close.setAccessible(true);
            Method authenticated = connectionType.getDeclaredMethod("authenticated");
            authenticated.setAccessible(true);
            Field active = AppWebSocketGateway.class.getDeclaredField("active");
            active.setAccessible(true);
            Object clientHello = WebSocketEnvelopeCodec.decode(hello("", null, ""));

            acceptHello.invoke(gateway, controller, clientHello);
            assertThat(active.get(gateway)).isSameAs(controller);
            assertThat(authenticated.invoke(controller)).isEqualTo(true);

            // The timeout wins while a valid hello is waiting to enter the gateway.
            close.invoke(expired, 4_003, "client_hello timeout");
            assertThat(expiredCloseCode).hasValue(4_003);
            assertThat(authenticated.invoke(expired)).isEqualTo(false);
            acceptHello.invoke(gateway, expired, clientHello);

            assertThat(controllerCloseCode).hasValue(0);
            assertThat(active.get(gateway)).isSameAs(controller);
            assertThat(authenticated.invoke(expired)).isEqualTo(false);
            assertThat(expiredCloseCode).hasValue(4_003);
        }
    }

    @Test
    void closesASlowClientAtTheOutboundQueueBoundaryWithoutBlockingTheAuthority() throws Exception {
        AtomicInteger closeCode = new AtomicInteger();
        AtomicInteger dispatched = new AtomicInteger();
        CountDownLatch firstDispatch = new CountDownLatch(1);
        Session session = (Session) Proxy.newProxyInstance(Session.class.getClassLoader(), new Class<?>[] {Session.class}, (
                                                                                                                                   proxy,
                                                                                                                                   method,
                                                                                                                                   arguments
                                                                                                                           ) -> {
            if (method.getName().equals("sendText")) {
                dispatched.incrementAndGet();
                firstDispatch.countDown();
                // Deliberately retain the Callback: this simulates a
                // client whose network send never drains.
                return null;
            }
            if (method.getName().equals("close") && arguments != null && arguments.length == 3) {
                closeCode.set(((Number) arguments[0]).intValue());
                return null;
            }
            if (method.getReturnType().equals(boolean.class)) {
                return false;
            }
            if (method.getReturnType().equals(long.class)) {
                return 0L;
            }
            return null;
        });
        try (BrowserSecurity security = new BrowserSecurity();
                AppWebSocketGateway gateway =
                new AppWebSocketGateway(security, AppWebSocketGatewayTest::unsupportedServer, ignored -> {})) {
            Class<?> connectionType = Class.forName(AppWebSocketGateway.class.getName() + "$Connection");
            Constructor<?> constructor =
                    connectionType.getDeclaredConstructor(AppWebSocketGateway.class, String.class, Session.class);
            constructor.setAccessible(true);
            Object connection = constructor.newInstance(gateway, "slow-client", session);
            Method send = connectionType.getDeclaredMethod("send", String.class);
            send.setAccessible(true);

            assertThat(send.invoke(connection, "frame-0")).isEqualTo(true);
            assertThat(firstDispatch.await(5, TimeUnit.SECONDS)).isTrue();
            for (int index = 1; index < 2_048; index++) {
                assertThat(send.invoke(connection, "frame-" + index)).isEqualTo(true);
            }
            assertThat(dispatched).hasValue(1);
            assertThat(send.invoke(connection, "overflow")).isEqualTo(false);
            assertThat(closeCode).hasValue(1_013);
        }
    }

    private static LongoWebServer testServer() {
        return new LongoWebServer(() -> new LongoAppServer("web-test", ignored -> {
            throw new UnsupportedOperationException("No coding run is needed by this test");
        }));
    }

    private static LongoAppServer unsupportedServer() {
        return new LongoAppServer("web-test", ignored -> {
            throw new UnsupportedOperationException("No coding run is needed by this test");
        });
    }

    private static void authenticate(HttpClient browser, LongoWebServer server) throws Exception {
        URI root = server.uri();
        HttpResponse<Void> response = browser.send(HttpRequest
                    .newBuilder(root.resolve("_bootstrap"))
                    .header("Origin", origin(root))
                    .header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString(token(server)))
                    .build(), HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(204);
    }

    private static WebSocket connect(HttpClient client, URI root, String origin, WebSocket.Listener listener) {
        URI websocket = URI.create("ws://" + root.getHost() + ":" + root.getPort() + "/_app");
        return client
            .newWebSocketBuilder()
            .header("Origin", origin)
            .connectTimeout(Duration.ofSeconds(2))
            .buildAsync(websocket, listener)
            .join();
    }

    private static String hello(String epoch, Long cursor, String capability) throws Exception {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("type", "client_hello");
        value.put("protocolVersion", 1);
        value.put("epoch", epoch);
        value.put("cursor", cursor);
        value.put("capability", capability);
        return JSON.writeValueAsString(value);
    }

    private static String appFrame(String payload) throws Exception {
        return appFrame("init", payload);
    }

    private static String appFrame(String clientFrameId, String payload) throws Exception {
        return JSON.writeValueAsString(Map.of("type", "app_frame", "clientFrameId", clientFrameId, "payload", payload));
    }

    private static String initializeRequest() {
        return """
                {"jsonrpc":"2.0","id":"init","method":"initialize",
                 "params":{"protocolVersion":"2","clientVersion":"web-test",
                 "capabilities":{"assistantDeltas":true,
                 "approvalRequests":true,"questionRequests":false,"artifactRanges":true,
                 "workspaceDiffPages":true}}}
                """
            .replace("\n", "");
    }

    private static String runStartRequest() {
        return """
                {"jsonrpc":"2.0","id":"start","method":"run/start",
                 "params":{"prompt":{"version":1,"parts":[{"kind":"TEXT",
                 "text":"Stream across renderer disconnect","referenceType":"","referenceId":"",
                 "referenceLabel":"","attributes":{}}],"attachments":[],"metadata":{}},
                 "inputId":"msg-disconnect-stream","sessionId":"","intent":"NORMAL",
                 "approvalPolicy":"REQUEST_APPROVAL",
                 "collaborationMode":"DEFAULT","modelProfileId":"","metadata":{}}}
                """
            .replace("\n", "");
    }

    private static CodeTask streamingTask(AgentModel model, Path root) {
        try {
            CodeWorkspace workspace = CodeWorkspace
                .builder(root)
                .artifactDirectory(root.resolve("artifacts"))
                .build();
            AgentRunner runner = AgentRunners.create();
            CodeAgentService service = new CodeAgentService(runner, model, workspace);
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    return service;
                }

                @Override
                public void close() {
                    runner.close();
                    workspace.close();
                }
            };
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static CodeTask approvalTask(AgentModel model, Path root, ApprovalProvider approvals) {
        try {
            CodeWorkspace workspace =
                    CodeWorkspace.builder(root).artifactDirectory(root.resolve("approval-artifacts")).build();
            AgentRunner runner = AgentRunners.create(AgentRunnerOptions
                .builder()
                .toolAdmissionGate(
                        new ToolPolicyAdmissionGate(context -> CompletableFuture.completedFuture(
                                        context.call().toolName().equals("apply_patch")
                                        ? PolicyDecision.requireApproval("test.patch-approval",
                                                "Patch requires exact review", "test.patch")
                                        : PolicyDecision.allow("test.allow", "Test permits this tool")), approvals,
                                Set.of(CodeWorkspace.READ_CAPABILITY, CodeWorkspace.WRITE_CAPABILITY,
                                        CodeWorkspace.COMMAND_CAPABILITY), Clock.systemUTC()))
                .build());
            CodeAgentService service = new CodeAgentService(runner, model, workspace);
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    return service;
                }

                @Override
                public void close() {
                    runner.close();
                    workspace.close();
                }
            };
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static String token(LongoWebServer server) {
        return server.bootstrapUri().getRawFragment().substring("token=".length());
    }

    private static String origin(URI root) {
        return root.getScheme() + "://" + root.getHost() + ":" + root.getPort();
    }

    private static final class SocketInbox implements WebSocket.Listener {
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final BlockingQueue<Integer> closes = new LinkedBlockingQueue<>();
        private final AtomicReference<String> closeReason = new AtomicReference<>();
        private final AtomicReference<Throwable> transportFailure = new AtomicReference<>();
        private final StringBuilder partial = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeReason.set(reason);
            closes.add(statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            transportFailure.set(error);
        }

        JsonNode next() throws Exception {
            JsonNode message = nextOrNull();
            assertThat(message).as("WebSocket message").isNotNull();
            return message;
        }

        private JsonNode nextOrNull() throws Exception {
            String message = messages.poll(5, TimeUnit.SECONDS);
            return message == null ? null : JSON.readTree(message);
        }

        int awaitClose() throws InterruptedException {
            Integer code = closes.poll(5, TimeUnit.SECONDS);
            assertThat(code).as("WebSocket close code").isNotNull();
            return code;
        }

        SequencedPayload payloadUntil(String fragment) throws Exception {
            List<String> observed = new ArrayList<>();
            for (int frameIndex = 0; frameIndex < 4_096; frameIndex++) {
                JsonNode envelope = nextOrNull();
                if (envelope == null) {
                    break;
                }
                JsonNode sequence = envelope.get("seq");
                if (sequence == null || !sequence.isIntegralNumber()) {
                    continue;
                }
                if (envelope.get("type").stringValue().equals("app_frame")) {
                    String payload = envelope.get("payload").stringValue();
                    observed.add(payload);
                    if (payload.contains(fragment)) {
                        return new SequencedPayload(sequence.longValue(), payload);
                    }
                } else if (envelope.get("type").stringValue().equals("app_frames")) {
                    for (JsonNode payload : envelope.get("payloads")) {
                        observed.add(payload.stringValue());
                        if (payload.stringValue().contains(fragment)) {
                            return new SequencedPayload(sequence.longValue(), payload.stringValue());
                        }
                    }
                }
            }
            throw new AssertionError("App payload was not observed: " + fragment + "; observed=" + observed
                    + "; closeCode=" + closes.peek() + "; closeReason=" + closeReason.get()
                    + "; transportFailure=" + transportFailure.get());
        }
    }

    private record SequencedPayload(long sequence, String payload) {}

    private static final class StreamingGateModel implements AgentModel {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        private final AtomicReference<Consumer<ModelStreamEvent>> events = new AtomicReference<>();
        private final AtomicBoolean cancelled =
                new AtomicBoolean();

        @Override
        public String id() {
            return "disconnect-stream-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            events.set(eventSink);
            eventSink.accept(new ModelStreamEvent.OutputTextDelta("before-disconnect"));
            entered.countDown();
            response.whenComplete((ignored, failure) -> cancelled.set(response.isCancelled()));
            return response;
        }

        boolean awaitEntered() throws InterruptedException {
            return entered.await(5, TimeUnit.SECONDS);
        }

        void finishWhileRendererIsDisconnected() {
            Consumer<ModelStreamEvent> sink = events.get();
            if (sink == null) {
                throw new IllegalStateException("Model was not entered");
            }
            sink.accept(new ModelStreamEvent.OutputTextDelta("while-disconnected"));
            response.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer-disconnect"),
                    "before-disconnect while-disconnected complete", List.of())));
        }

        boolean wasCancelled() {
            return cancelled.get();
        }
    }

    private static final class ToolGateModel implements AgentModel {
        private final CountDownLatch firstTurn = new CountDownLatch(1);
        private final CountDownLatch secondTurn = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> toolCall = new CompletableFuture<>();
        private final AtomicInteger turns = new AtomicInteger();

        @Override
        public String id() {
            return "disconnect-tool-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                eventSink.accept(new ModelStreamEvent.OutputTextDelta("before-tool-disconnect"));
                firstTurn.countDown();
                return toolCall;
            }
            secondTurn.countDown();
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "answer-tool-disconnect"), "Read completed while the renderer was disconnected", List.of())));
        }

        boolean awaitFirstTurn() throws InterruptedException {
            return firstTurn.await(5, TimeUnit.SECONDS);
        }

        void releaseReadToolCall() {
            toolCall.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("tool-request"), "",
                    List.of(
                            new ToolCall(ToolCallId.of("read-disconnected"), "read_file",
                                    "{\"path\":\"Target.java\",\"maxBytes\":4096}")))));
        }

        boolean awaitSecondTurn() throws InterruptedException {
            return secondTurn.await(5, TimeUnit.SECONDS);
        }

        int turns() {
            return turns.get();
        }
    }

    private static final class ApprovalGateModel implements AgentModel {
        private final String patchArguments;
        private final CountDownLatch firstTurn = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> patchCall = new CompletableFuture<>();
        private final AtomicInteger turns = new AtomicInteger();

        private ApprovalGateModel(String patchArguments) {
            this.patchArguments = patchArguments;
        }

        @Override
        public String id() {
            return "disconnect-approval-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                eventSink.accept(new ModelStreamEvent.OutputTextDelta("before-approval-disconnect"));
                firstTurn.countDown();
                return patchCall;
            }
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "answer-approval-disconnect"), "Approved patch completed after reconnect", List.of())));
        }

        boolean awaitFirstTurn() throws InterruptedException {
            return firstTurn.await(5, TimeUnit.SECONDS);
        }

        void releasePatchCall() {
            patchCall.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("patch-request"), "",
                    List.of(new ToolCall(ToolCallId.of("patch-disconnected"), "apply_patch", patchArguments)))));
        }

        int turns() {
            return turns.get();
        }
    }
}
