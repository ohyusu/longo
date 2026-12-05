package io.github.ohyusu.longo.client;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ModelProgressClientTest {
    private static final SessionRef SESSION = SessionRef.of("original-scope", "original-session");
    private static final TurnRef TURN = TurnRef.of(SESSION, "original-turn");
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "issuer", "subject", CommandIntentInput.ActorKind.HUMAN);

    @Test void bothClientsReadTheOriginalTargetWithCurrentCredentialsAndNoCommandOrRetry() throws Exception {
        var answer = new AtomicReference<>(new ModelProgressResponse(TURN,
                Optional.of(new ModelProgressResponse.Preview("stream", 8, "preview", false, true))));
        var requests = new AtomicInteger();
        var credential = new AtomicReference<>("first");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            try {
                requests.incrementAndGet();
                assertEquals("GET", exchange.getRequestMethod());
                assertEquals("/v1/sessions/original-session/turns/original-turn/model-progress", exchange.getRequestURI().getPath());
                assertEquals("original-scope", exchange.getRequestHeaders().getFirst("CFA-Command-Scope"));
                assertEquals("Bearer " + credential.get(), exchange.getRequestHeaders().getFirst("Authorization"));
                assertNull(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                byte[] bytes = SessionObservationCodec.encode(answer.get()).bytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally { exchange.close(); }
        });
        server.start();
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (AgentClient client = AgentClient.open(ClientOptions.of(uri, credential::get, "issuer", "subject",
                ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(3), 1_048_576, 1_048_576));
                SessionHandle session = client.session(SESSION)) {
            assertEquals(answer.get(), session.modelProgress(TURN).toCompletableFuture().get(4, TimeUnit.SECONDS));
            credential.set("rotated");
            var raw = new SessionClient(uri, credential::get, ACTOR, Duration.ofSeconds(3));
            assertEquals(answer.get(), raw.modelProgress(TURN));
            answer.set(ModelProgressResponse.unavailable(TurnRef.of(SESSION, "wrong-turn")));
            var failure = assertThrows(ExecutionException.class,
                    () -> session.modelProgress(TURN).toCompletableFuture().get(4, TimeUnit.SECONDS));
            assertInstanceOf(ReadFailure.class, failure.getCause());
            assertThrows(java.io.IOException.class, () -> raw.modelProgress(TURN));
            assertEquals(4, requests.get());
        } finally { server.stop(0); }
    }
}
