package example.httpconsumer;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Exercises a real authenticated Local listener with only the HTTP Maven dependency. */
public final class HttpConsumer {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    public static void main(String[] args) throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        AgentModel model = new AgentModel() {
            @Override public String id() {
                return "http-release-fixture";
            }

            @Override public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                modelCalls.incrementAndGet();
                return CompletableFuture.failedFuture(new IllegalStateException("Observation must not call the model"));
            }
        };
        Agent definition = Agent.builder().id("http-release").instructions("Answer exactly").model(model).build();
        var actor = new CommandIntentInput.IntentActor("release-test", "consumer", CommandIntentInput.ActorKind.SERVICE);
        var principal = new SessionPrincipal("tenant", "app", actor, "sha256:" + "a".repeat(64),
                Set.of(SessionPrincipal.Permission.READ));
        var denied = new SessionPrincipal("tenant", "app", actor, "sha256:" + "a".repeat(64), Set.of());
        try (HarnessAgent owner = HarnessAgent.of(definition, AgentHarness.builder().build());
                SessionHttpServer server = SessionHttpServer.localV1(owner, token -> switch (token) {
                    case "read-fixture" -> Optional.of(principal);
                    case "denied-fixture" -> Optional.of(denied);
                    default -> Optional.empty();
                }, "tenant", "app", 0, 2, 8)) {
            require("127.0.0.1".equals(server.uri().getHost()) && server.uri().getPort() > 0, "Not a loopback listener");
            URI scope = server.uri().resolve("/v1/session-scope");
            HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
            assertError(get(client, scope, null), 401, "UNAUTHENTICATED");
            assertError(get(client, scope, "denied-fixture"), 403, "FORBIDDEN");
            HttpResponse<byte[]> accepted = get(client, scope, "read-fixture");
            require(accepted.statusCode() == 200, "Authorized scope request failed: " + accepted.statusCode());
            require(!ObservationReader.parentScope(accepted.body()).scope().isBlank(), "Missing original scope");
            require(modelCalls.get() == 0, "Scope observation invoked the model");
        }
        System.out.println("HTTP_BOM_CONSUMER_OK");
    }

    private static HttpResponse<byte[]> get(HttpClient client, URI uri, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void assertError(HttpResponse<byte[]> response, int status, String code) {
        require(response.statusCode() == status, "Unexpected HTTP status: " + response.statusCode());
        require(ErrorEnvelopeReader.read(response.body(), 65_536).error().code().equals(code),
                "Unexpected error classification");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
