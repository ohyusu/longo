package example.outputbudget;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelCatalog;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Owned current-source probe. All HTTP requests terminate at its own numeric loopback peer. */
public final class SessionOutputBudgetProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration DEADLINE = Duration.ofSeconds(4);

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("One owned output directory is required");
        Path owned = Path.of(args[0]).toAbsolutePath();
        Files.createDirectories(owned);
        List<Map<String, Object>> cases = new ArrayList<>();
        cases.add(reopen(owned.resolve("explicit-to-default"), "8192", null));
        cases.add(reopen(owned.resolve("automatic-to-explicit"), null, "8192"));
        cases.add(reopen(owned.resolve("explicit-stable"), "8192", "8192"));
        cases.add(reopen(owned.resolve("automatic-stable"), null, null));
        cases.add(distinctIdentity(owned.resolve("identity")));
        cases.add(titleCap(owned.resolve("title")));
        long passed = cases.stream().filter(item -> Boolean.TRUE.equals(item.get("passed"))).count();
        Map<String, Object> summary = Map.of("cases", cases, "total", cases.size(), "passed", passed,
                "scope", "Real catalog reopen and Host configuration/Factory serialization; real adapter loopback; no live Host or paid provider");
        Files.writeString(owned.resolve("result.json"), JSON.writeValueAsString(summary) + "\n");
        System.out.println(JSON.writeValueAsString(summary));
        if (passed != cases.size()) throw new AssertionError("Session output budget semantics changed: " + passed + "/" + cases.size());
    }

    private static Map<String, Object> reopen(Path owned, String initialLimit, String nextLimit) throws Exception {
        Path workspace = Files.createDirectories(owned.resolve("workspace"));
        Path catalog = owned.resolve("sessions");
        ProductHostConfiguration original = configuration(workspace, owned, initialLimit);
        SessionId session = SessionId.of("budget-session");
        ProductSessionStore first = new ProductSessionStore(catalog, workspace, original.modelProfile());
        ProductModelProfile published = first.prepareForRun(session, CodeRunIntent.NORMAL);
        ProductHostConfiguration restarted = configuration(workspace, owned, nextLimit);
        ProductSessionStore reopened = new ProductSessionStore(catalog, workspace, restarted.modelProfile());
        ProductModelProfile retained = reopened.runBindingForOpen(session, CodeRunIntent.NORMAL).modelProfile();
        ProductHostConfiguration effective = restarted.forModelProfile(retained);
        JsonNode body = wire(effective, Map.of());
        String expectedWire = original.automaticDeepSeekOutputBudget() ? "omitted" : String.valueOf(original.maxOutputTokens());
        String observedWire = limit(body);
        boolean persistedExactly = published.equals(retained);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("case", owned.getFileName().toString());
        result.put("persistedExactly", persistedExactly);
        result.put("publishedCeiling", published.maxOutputTokens());
        result.put("originalAutomatic", original.automaticDeepSeekOutputBudget());
        result.put("restartedProcessAutomatic", restarted.automaticDeepSeekOutputBudget());
        result.put("retainedCeiling", retained.maxOutputTokens());
        result.put("effectiveCeiling", effective.maxOutputTokens());
        result.put("effectiveAutomatic", effective.automaticDeepSeekOutputBudget());
        result.put("expectedWireLimit", expectedWire);
        result.put("observedWireLimit", observedWire);
        result.put("passed", persistedExactly && original.maxOutputTokens() == effective.maxOutputTokens()
                && original.automaticDeepSeekOutputBudget() == effective.automaticDeepSeekOutputBudget()
                && expectedWire.equals(observedWire));
        return result;
    }

    private static Map<String, Object> distinctIdentity(Path owned) throws Exception {
        Path workspace = Files.createDirectories(owned.resolve("workspace"));
        ProductHostConfiguration automatic = configuration(workspace, owned, null);
        ProductHostConfiguration explicit = configuration(workspace, owned, String.valueOf(automatic.maxOutputTokens()));
        String automaticId = catalog(automatic).defaultProfileId();
        String explicitId = catalog(explicit).defaultProfileId();
        return Map.of("case", "equal-ceiling-distinct-mode", "automaticProfileId", automaticId,
                "explicitProfileId", explicitId, "ceiling", automatic.maxOutputTokens(),
                "profilesEqual", automatic.modelProfile().equals(explicit.modelProfile()),
                "passed", !automatic.modelProfile().equals(explicit.modelProfile()) && !automaticId.equals(explicitId));
    }

    private static Map<String, Object> titleCap(Path owned) throws Exception {
        Path workspace = Files.createDirectories(owned.resolve("workspace"));
        ProductHostConfiguration title = ProductModelCatalog.titleGenerationConfiguration(configuration(workspace, owned, null));
        JsonNode body = wire(title, Map.of("maxTokens", 64));
        return Map.of("case", "explicit-title-request-cap", "observedWireLimit", limit(body),
                "passed", body.has("max_tokens") && body.get("max_tokens").intValue() == 64);
    }

    private static ProductModelCatalog catalog(ProductHostConfiguration configuration) {
        return ProductModelCatalog.from(configuration, ignored -> ProductModelCapabilityProfile.unknown(), ignored -> true);
    }

    private static ProductHostConfiguration configuration(Path workspace, Path owned, String limit) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("LONGO_PROVIDER", "deepseek");
        environment.put("LONGO_MODEL", "deepseek-flash");
        environment.put("DEEPSEEK_API_KEY", "owned-synthetic-probe-key");
        environment.put("LONGO_DEEPSEEK_REASONING_EFFORT", "high");
        environment.put("LONGO_SESSION_DIRECTORY", owned.resolve("sessions").toString());
        environment.put("LONGO_PRODUCT_STATE_FILE", owned.resolve("state/product.json").toString());
        if (limit != null) environment.put("LONGO_MAX_OUTPUT_TOKENS", limit);
        return ProductHostConfiguration.fromEnvironment(environment, workspace);
    }

    private static JsonNode wire(ProductHostConfiguration effective, Map<String, Object> options) throws Exception {
        ModelRequest request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("budget-input"), "Reply ok")), List.of(), options);
        // This invokes the Factory's actual adapter serializer without making an official-network request.
        JsonNode factoryBody;
        try (var handle = ProductModelFactory.create(effective)) {
            Method encoder = DeepSeekChatCompletionsModel.class.getDeclaredMethod("requestBody", ModelRequest.class);
            encoder.setAccessible(true);
            factoryBody = JSON.readTree((byte[]) encoder.invoke(handle.model(), request));
        }
        CompletableFuture<byte[]> received = new CompletableFuture<>();
        HttpServer peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/chat/completions", exchange -> {
            try {
                byte[] body = exchange.getRequestBody().readNBytes(65_537);
                if (body.length > 65_536) throw new IllegalStateException("Probe request exceeded its byte cap");
                received.complete(body);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                String response = "data: {\"id\":\"budget-response\",\"model\":" + JSON.writeValueAsString(effective.model())
                        + ",\"choices\":[{\"index\":0,"
                        + "\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
                exchange.getResponseBody().write(response.getBytes(StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException | Error failure) {
                received.completeExceptionally(failure);
                throw failure;
            } finally {
                exchange.close();
            }
        });
        try {
            peer.start();
            URI endpoint = URI.create("http://127.0.0.1:" + peer.getAddress().getPort());
            DeepSeekChatCompletionsModel adapter = effective.automaticDeepSeekOutputBudget()
                    ? DeepSeekChatCompletionsModel.withProviderManagedOutputBudget(endpoint, "owned-synthetic-probe-key", effective.model(),
                            effective.maxOutputTokens(), effective.deepSeekEffort().orElseThrow(), DEADLINE)
                    : new DeepSeekChatCompletionsModel(endpoint, "owned-synthetic-probe-key", effective.model(), effective.maxOutputTokens(),
                            effective.deepSeekEffort().orElseThrow(), DEADLINE);
            try {
                adapter.generate(request, new ModelCallContext(RunId.of("budget-run"), TurnId.of("budget-turn"),
                        Instant.now().plus(DEADLINE), () -> false), ignored -> {}).toCompletableFuture().get(6, TimeUnit.SECONDS);
                JsonNode observed = JSON.readTree(received.get(1, TimeUnit.SECONDS));
                if (!factoryBody.equals(observed)) throw new AssertionError("Loopback adapter body differs from actual Factory serializer");
                return observed;
            } finally {
                adapter.close();
            }
        } finally {
            peer.stop(0);
        }    }

    private static String limit(JsonNode body) {
        return body.has("max_tokens") ? String.valueOf(body.get("max_tokens").intValue()) : "omitted";
    }
}
