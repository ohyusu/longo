package io.github.ohyusu.longo.client;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.PauseCauseRef;
import io.github.ohyusu.longo.api.session.PauseTurnRequest;
import io.github.ohyusu.longo.api.session.ResumeTurnRequest;
import io.github.ohyusu.longo.api.session.UpdateSessionRequest;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.protocol.decode.MaterialReadException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SessionClientContractTest {
    private static final CommandIntentInput.IntentActor ACTOR =
            new CommandIntentInput.IntentActor("issuer", "alice", CommandIntentInput.ActorKind.HUMAN);

    @Test
    void exactCommandKeepsOriginalScopeKeyTypedBodyAndChecksReceiptFingerprint() throws Exception {
        var command = command();
        String receipt;
        try (var fixture = getClass().getResourceAsStream("/submit-accepted.json")) {
            receipt = new String(fixture.readAllBytes(), StandardCharsets.UTF_8)
                .replace("sha256:" + "a".repeat(64), CommandIntentCodec.encode(command).digest());
        }
        AtomicReference<String> received = new AtomicReference<>();
        AtomicReference<String> credential = new AtomicReference<>("credential-one");
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        byte[] reply = receipt.getBytes(StandardCharsets.UTF_8);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            received.set(
                            exchange.getRequestMethod() + " " + exchange.getRequestURI() + "\n"
                    + exchange.getRequestHeaders().getFirst("CFA-Command-Scope") + "\n"
                    + exchange.getRequestHeaders().getFirst("Idempotency-Key") + "\n"
                    + exchange.getRequestHeaders().getFirst("Authorization") + "\n"
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            var client = client(server, credential::get);
            assertThat(client.command("original-key", command).kind()).isEqualTo(CommandReceipt.Kind.SUBMIT);
            assertThat(received.get())
                .isEqualTo(
                        "POST /v1/sessions/session-1/turns\nchild-scope\noriginal-key\nBearer credential-one\n"
                        + "{\"input\":{\"content\":[{\"text\":\"hello\",\"type\":\"text\"}]}}");
            credential.set("credential-two");
            client.command("original-key", command);
            assertThat(received.get()).contains("Bearer credential-two");
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wrongReceiptRemainsUnknownAndRedirectDoesNotLeakCredentialOrCauseNewRequest() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(202);
        byte[] wrong;
        try (var fixture = getClass().getResourceAsStream("/submit-accepted.json")) {
            wrong = fixture.readAllBytes();
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.getResponseHeaders().set("Location", "/unexpected");
            exchange.sendResponseHeaders(status.get(), wrong.length);
            exchange.getResponseBody().write(wrong);
            exchange.close();
        });
        server.start();
        try {
            var client = client(server, () -> "credential");
            assertThatThrownBy(() -> client.command("original-key", command()))
                .isInstanceOfSatisfying(SessionClientException.class, failure -> assertThat(failure.reason())
                    .isEqualTo(SessionClientException.Reason.INVALID_REPLY));
            status.set(307);
            assertThatThrownBy(() -> client.command("original-key", command()))
                .isInstanceOfSatisfying(SessionClientException.class, failure -> assertThat(failure.status())
                    .isEqualTo(307));
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void bodySubscriberRejectsOversizedResponseWithoutAllocatingTheWholeBody() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 4_194_305);
            try {
                byte[] block = new byte[8192];
                for (int i = 0; i < 512; i++) {
                    exchange.getResponseBody().write(block);
                }
                exchange.getResponseBody().write(1);
            } catch (IOException disconnected) {
                // The bounded consumer may close as soon as the extra byte arrives.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            assertThatThrownBy(() -> client(server, () -> "credential").creationScope())
                .isInstanceOfSatisfying(SessionClientException.class, failure -> assertThat(failure.reason())
                    .isEqualTo(SessionClientException.Reason.TRANSPORT));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explicitPagesKeepOriginalScopeAndCursorWithoutImplicitReplacement() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().toString();
            requests.add(path + " " + exchange.getRequestHeaders().getFirst("CFA-Command-Scope"));
            byte[] body = (path.equals("/v1/sessions/s/snapshots/snapshot/pages/snapshot.commands.0")
                    ? "{\"snapshotRef\":\"snapshot\"," + "\"collection\":\"commands\",\"readCut\":{},\"items\":[]}"
                    : "{\"apiVersion\":\"1\"}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = client(server, () -> "credential");
            var session = SessionRef.of("original-scope", "s");
            var turn = TurnRef.of(session, "t");
            client.snapshotPage(session, "snapshot", "snapshot.commands.0");
            client.events(session, "original.cursor");
            client.outputs(turn, "original.outputs.100");
            client.effects(turn, "original.effects.0");
            assertThat(requests)
                .containsExactly("/v1/sessions/s/snapshots/snapshot/pages/snapshot.commands.0 original-scope",
                        "/v1/sessions/s/events?cursor=original.cursor original-scope",
                        "/v1/sessions/s/turns/t/outputs?cursor=original.outputs.100 original-scope",
                        "/v1/sessions/s/turns/t/effects?cursor=original.effects.0 original-scope");
            assertThatThrownBy(() -> client.events(session, "cursor&reset=true")).isInstanceOf(
                    IllegalArgumentException.class);
            assertThat(requests).hasSize(4);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void typedMessageMaterialRejectsSubstitutedBytesAndPreservesContent() throws Exception {
        List<MessageContent> content = List.of(MessageContent.text("原始内容"));
        var original = PublicContentCodec.messagePayload(content);
        AtomicReference<byte[]> body = new AtomicReference<>(original.bytes());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            byte[] bytes = body.get();
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var client = client(server, () -> "credential");
            assertThat(client.messageMaterial("scope", original.digest(), original.byteLength()).content()).isEqualTo(
                    content);
            body.set(PublicContentCodec.messagePayload(List.of(MessageContent.text("替换内容"))).bytes());
            assertThatThrownBy(() -> client.messageMaterial("scope", original.digest(), original.byteLength()))
                .isInstanceOf(MaterialReadException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unsupportedCommandsAreRejectedBeforeNetworkOrCredentialAccess() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger credentialReads = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            var client = client(server, () -> {
                credentialReads.incrementAndGet();
                return "credential";
            });
            var session = SessionRef.of("child-scope", "session-1");
            var turn = TurnRef.of(session, "turn-1");
            List<CommandIntentInput> unsupported = List.of(
                    new CommandIntentInput.UpdateSession(session, ACTOR,
                            new UpdateSessionRequest(0, OptionalLong.of(1), OptionalLong.empty(),
                                    OptionalLong.empty(), OptionalLong.empty(), Set.of()), Optional.empty()),
                    new CommandIntentInput.PauseTurn(turn, ACTOR, new PauseTurnRequest("pause"), Optional.empty()),
                    new CommandIntentInput.ResumeTurn(turn, ACTOR,
                            new ResumeTurnRequest(PauseCauseRef.of(turn, CommandRef.of("child-scope", "pause-1"))),
                            Optional.empty()));
            for (CommandIntentInput command : unsupported) {
                assertThatThrownBy(() -> client.command("original-key", command))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("SessionClient")
                    .hasMessageContaining("AgentClient");
            }
            assertThat(calls).hasValue(0);
            assertThat(credentialReads).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    private static SessionClient client(HttpServer server, Supplier<String> credential) {
        return new SessionClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), credential, ACTOR,
                Duration.ofSeconds(5));
    }

    private static CommandIntentInput.Submit command() {
        return new CommandIntentInput.Submit(SessionRef.of("child-scope", "session-1"), ACTOR,
                new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(List.of(MessageContent.text(
                                        "hello")), Optional.empty()), Optional.empty(), OptionalLong.empty(),
                        Optional.empty()), Optional.empty());
    }
}
