package io.github.ohyusu.longo.client;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.ContentReadOptions;
import io.github.ohyusu.longo.api.session.IntentFingerprint;
import io.github.ohyusu.longo.api.session.OutputCursor;
import io.github.ohyusu.longo.api.session.OutputPage;
import io.github.ohyusu.longo.api.session.PageReadLimits;
import io.github.ohyusu.longo.api.session.PublicContent;
import io.github.ohyusu.longo.api.session.PublicMaterialRef;
import io.github.ohyusu.longo.api.session.ReadFailure;
import io.github.ohyusu.longo.api.session.SessionHandle;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.session.TurnResponse;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AgentClientResponseLimitTest {
    private static final int MAX_PAGE_BYTES = 4_194_304;
    private static final int MAX_CONTENT_BYTES = 16_777_216;
    private static final SessionRef SESSION = SessionRef.of("child-scope", "session-1");
    private static final TurnRef TURN = TurnRef.of(SESSION, "turn-1");
    private static final String TURN_PATH = "/v1/sessions/session-1/turns/turn-1";
    private static final String OUTPUT_PATH = TURN_PATH + "/outputs";
    private static final List<MessageContent> CONTENT = List.of(MessageContent.text("original content 原始内容"));
    private static final CommandIntentInput.IntentActor ACTOR =
            new CommandIntentInput.IntentActor("issuer", "alice", CommandIntentInput.ActorKind.HUMAN);

    @Test
    void digestOnlyContentExceedingReadOptionsReportsByteLimit() throws Exception {
        var material = PublicContentCodec.messagePayload(CONTENT);
        var reference = PublicMaterialRef.of(material.digest(), PublicMaterialRef.Kind.MESSAGE);
        String path = "/v1/materials/" + material.digest();
        try (Server server = Server.single(path, 200, material.bytes(), true);
                AgentClient client = server.client(MAX_PAGE_BYTES, MAX_CONTENT_BYTES);
                SessionHandle session = client.session(SESSION)) {
            assertTrue(reference.expectedByteLength().isEmpty(), "The request must reach the receive path");
            assertByteLimit(session.content(reference, ContentReadOptions.of(material.byteLength() - 1)));
            assertSingleRead(server, path);
        }
    }

    @Test
    void digestOnlyContentExceedingClientLimitReportsByteLimit() throws Exception {
        var material = PublicContentCodec.messagePayload(CONTENT);
        var reference = PublicMaterialRef.of(material.digest(), PublicMaterialRef.Kind.MESSAGE);
        String path = "/v1/materials/" + material.digest();
        try (Server server = Server.single(path, 200, material.bytes(), false);
                AgentClient client = server.client(MAX_PAGE_BYTES, material.byteLength() - 1);
                SessionHandle session = client.session(SESSION)) {
            assertTrue(reference.expectedByteLength().isEmpty(), "No declared length may reject before transport");
            assertByteLimit(session.content(reference, ContentReadOptions.of(material.byteLength())));
            assertSingleRead(server, path);
        }
    }

    @Test
    void completeObservationsRespectClientAndPageReceiveLimitsWithoutAdvancingCursor() throws Exception {
        byte[] turnBytes = turnBytes();
        TurnResponse original = ObservationReader.turn(turnBytes);
        OutputCursor cursor = OutputCursor.first(original);
        byte[] outputBytes = SessionObservationCodec.encode(outputPage(original)).bytes();
        try (Server server = new Server(Map.of(
                        TURN_PATH, new Reply(200, turnBytes, false),
                        OUTPUT_PATH, new Reply(200, outputBytes, true)));
                AgentClient smallClient = server.client(turnBytes.length - 1, MAX_CONTENT_BYTES);
                SessionHandle smallSession = smallClient.session(SESSION);
                AgentClient client = server.client(MAX_PAGE_BYTES, MAX_CONTENT_BYTES);
                SessionHandle session = client.session(SESSION)) {
            assertAll(
                    () -> assertByteLimit(smallSession.turn(TURN)),
                    () -> assertByteLimit(session.outputs(cursor, PageReadLimits.of(1, outputBytes.length - 1))),
                    () -> {
                        assertEquals(2, server.requests.size(), "Each read sends once without replacement");
                        assertEquals(TURN_PATH, server.requests.get(0).path());
                        Request output = server.requests.get(1);
                        assertEquals(OUTPUT_PATH, output.path());
                        assertEquals("cursor=outputs-1", output.query());
                        assertEquals(SESSION.scope(), output.scope());
                        assertEquals("outputs-1", cursor.token());
                        assertEquals(original.readCut(), cursor.readCut());
                    });
        }
    }

    @Test
    void exactByteLimitsReturnCompleteMaterialAndObservations() throws Exception {
        var material = PublicContentCodec.messagePayload(CONTENT);
        byte[] turnBytes = turnBytes();
        TurnResponse original = ObservationReader.turn(turnBytes);
        OutputPage expectedPage = outputPage(original);
        byte[] outputBytes = SessionObservationCodec.encode(expectedPage).bytes();
        String materialPath = "/v1/materials/" + material.digest();
        try (Server server = new Server(Map.of(
                        materialPath, new Reply(200, material.bytes(), true),
                        TURN_PATH, new Reply(200, turnBytes, false),
                        OUTPUT_PATH, new Reply(200, outputBytes, true)));
                AgentClient client = server.client(turnBytes.length, material.byteLength());
                SessionHandle session = client.session(SESSION)) {
            PublicContent.Message content = assertInstanceOf(PublicContent.Message.class,
                    await(session.content(PublicMaterialRef.of(material.digest(), PublicMaterialRef.Kind.MESSAGE),
                            ContentReadOptions.of(material.byteLength()))));
            assertEquals(CONTENT, content.content());
            TurnResponse turn = await(session.turn(TURN));
            assertEquals(TURN, turn.turn().turnRef());
            assertEquals(original.readCut(), turn.readCut());
            OutputCursor cursor = OutputCursor.first(turn);
            OutputPage page = await(session.outputs(cursor, PageReadLimits.of(1, outputBytes.length)));
            assertEquals(expectedPage, page);
            assertTrue(cursor.next(page).isEmpty());
            assertEquals(3, server.requests.size());
        }
    }

    @Test
    void oversizedAcceptedCommandRemainsUnconfirmedWithOriginalLookupAndOneSend() throws Exception {
        byte[] accepted = acceptedBytes();
        CommandKey key = CommandKey.of("original-submit-key");
        CommandLookupRef original = CommandLookupRef.of(SESSION.scope(), key);
        String path = "/v1/sessions/session-1/turns";
        try (Server server = Server.single(path, 202, accepted, false);
                AgentClient client = server.client(accepted.length - 1, MAX_CONTENT_BYTES);
                SessionHandle session = client.session(SESSION)) {
            var reply = await(session.submit(SubmitRequest.text("hello"), key));
            var uncertain = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, reply);
            assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT, uncertain.reason());
            assertEquals(original, uncertain.lookupRef());
            assertEquals(1, server.requests.size(), "An incomplete acceptance response must not trigger resubmission");
            Request sent = server.requests.get(0);
            assertEquals("POST", sent.method());
            assertEquals(path, sent.path());
            assertEquals(SESSION.scope(), sent.scope());
            assertEquals(key.value(), sent.key());
            assertArrayEquals(CommandIntentCodec.encodeRequest(submitIntent()).bytes(), sent.body());
        }
    }

    private static void assertByteLimit(CompletionStage<?> stage) {
        ExecutionException failure = assertThrows(ExecutionException.class, () -> await(stage));
        ReadFailure read = assertInstanceOf(ReadFailure.class, failure.getCause());
        assertEquals(ReadFailure.Reason.BYTE_LIMIT, read.reason());
        assertTrue(read.errorDeclaration().isEmpty());
    }

    private static void assertSingleRead(Server server, String path) {
        assertEquals(1, server.requests.size(), "The actual body limit must not trigger an automatic retry");
        Request request = server.requests.get(0);
        assertEquals("GET", request.method());
        assertEquals(path, request.path());
        assertEquals(SESSION.scope(), request.scope());
        assertEquals(null, request.key());
        assertEquals(0, request.body().length);
    }

    private static OutputPage outputPage(TurnResponse turn) {
        return OutputPage.of("outputs-1", turn.readCut(), List.of(), Optional.empty());
    }

    private static byte[] turnBytes() {
        String cut = "{\"scope\":\"child-scope\",\"revision\":\"8\",\"viewRef\":\"view-1\","
                + "\"observedAt\":\"2026-10-25T00:00:00.000000Z\"}";
        String turn = "{\"apiVersion\":\"1\",\"readCut\":" + cut + ",\"turn\":{"
                + "\"turnRef\":{\"sessionRef\":{\"scope\":\"child-scope\",\"sessionId\":\"session-1\"},"
                + "\"turnId\":\"turn-1\"},"
                + "\"submitCommandRef\":{\"scope\":\"child-scope\",\"commandId\":\"command-1\"},"
                + "\"revision\":\"7\",\"acceptedAt\":\"2026-10-25T00:00:00.000000Z\","
                + "\"binding\":{\"kind\":\"BOUND\",\"boundAt\":\"2026-10-25T00:00:00.000000Z\","
                + "\"historyHead\":\"0\",\"executionRef\":{\"kind\":\"CF_DURABLE\",\"runId\":\"run-1\"}},"
                + "\"progress\":{\"state\":\"RUNNING\"},"
                + "\"outputs\":{\"count\":\"0\",\"collectionRef\":\"outputs-1\"},"
                + "\"effects\":{\"coverage\":\"PARTIAL\",\"knownApplied\":\"0\",\"knownNotApplied\":\"0\","
                + "\"unknown\":\"0\",\"pending\":\"0\",\"collectionRef\":\"effects-1\"},"
                + "\"verification\":{\"state\":\"NOT_REQUESTED\"},"
                + "\"delivery\":{\"state\":\"NOT_REQUESTED\"}}}";
        return turn.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] acceptedBytes() throws IOException {
        CommandReceipt template;
        try (var stream = AgentClientResponseLimitTest.class.getResourceAsStream("/submit-accepted.json")) {
            assertNotNull(stream, "Complete accepted receipt fixture");
            template = CommandReceiptReader.readAccepted(stream.readAllBytes());
        }
        var fingerprint = IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,
                CommandIntentCodec.encode(submitIntent()).digest());
        var receipt = CommandReceipt.of(template.commandRef(), template.kind(), fingerprint,
                template.admittedRevision(), template.acceptedAt(), template.effectiveProfile(), template.result());
        return CommandReceiptCodec.encodeAccepted(receipt).bytes();
    }

    private static CommandIntentInput.Submit submitIntent() {
        return new CommandIntentInput.Submit(SESSION, ACTOR,
                new CommandIntentInput.SubmitRequest(
                        new CommandIntentInput.UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                        Optional.empty(), OptionalLong.empty(), Optional.empty()),
                Optional.empty());
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private record Reply(int status, byte[] body, boolean chunked) {}

    private record Request(String method, String path, String query, String scope, String key, byte[] body) {}

    private static final class Server implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final List<Request> requests = new CopyOnWriteArrayList<>();

        private Server(Map<String, Reply> replies) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            server.setExecutor(executor);
            server.createContext("/", exchange -> respond(exchange, replies));
            try {
                server.start();
            } catch (RuntimeException failure) {
                server.stop(0);
                executor.shutdownNow();
                throw failure;
            }
        }

        private static Server single(String path, int status, byte[] bytes, boolean chunked) throws IOException {
            return new Server(Map.of(path, new Reply(status, bytes, chunked)));
        }

        private AgentClient client(int maxPageBytes, int maxContentBytes) {
            URI authority = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            return AgentClient.open(ClientOptions.of(authority, () -> "credential", ACTOR.issuerId(),
                    ACTOR.subjectId(), ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(5),
                    maxPageBytes, maxContentBytes));
        }

        private void respond(HttpExchange exchange, Map<String, Reply> replies) throws IOException {
            try (exchange) {
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders().getFirst("CFA-Command-Scope"),
                        exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                        exchange.getRequestBody().readAllBytes()));
                Reply reply = replies.get(exchange.getRequestURI().getPath());
                if (reply == null) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status(), reply.chunked() ? 0 : reply.body().length);
                exchange.getResponseBody().write(reply.body());
            }
        }

        @Override
        public void close() throws InterruptedException {
            try {
                server.stop(0);
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Loopback server executor stopped");
            }
        }
    }
}
