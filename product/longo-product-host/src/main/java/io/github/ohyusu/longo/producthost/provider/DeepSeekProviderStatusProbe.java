package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Zero-generation Provider credential check. OpenAI-compatible Providers use
 * their model directory; Zhipu uses its documented authenticated file directory
 * because it does not publish a models endpoint.
 */
public final class DeepSeekProviderStatusProbe {
    private static final int MAX_RESPONSE_BYTES = 256 * 1_024;
    private static final int MAX_MODELS = 1_024;
    private static final Duration MAX_TIMEOUT = Duration.ofSeconds(10);
    private static final ObjectMapper JSON = JsonMapper
        .builder(JsonFactory
            .builder()
            .streamReadConstraints(StreamReadConstraints
                .builder()
                .maxNestingDepth(16)
                .maxDocumentLength(MAX_RESPONSE_BYTES)
                .maxTokenCount(16_384)
                .maxStringLength(1_024)
                .maxNameLength(128)
                .build())
            .build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    private DeepSeekProviderStatusProbe() {
    }

    public static AppProtocol.ProviderStatusResult check(ProductHostConfiguration configuration) {
        URI defaultBaseUrl = switch (configuration.provider()) {
            case DEEPSEEK -> URI.create(ProductModelFactory.DEEPSEEK_BASE_URL);
            case OPENAI -> URI.create("https://api.openai.com/v1");
            case OPENAI_COMPATIBLE -> configuration
                .baseUrl()
                .orElseThrow(() -> new IllegalArgumentException(
                        "OpenAI-compatible status requires an explicit Base URL"));
            case ZHIPU -> URI.create("https://open.bigmodel.cn/api/paas/v4");
            case ANTHROPIC -> throw new IllegalArgumentException(
                    "Authenticated model-directory status is unavailable for the anthropic provider");
        };
        Duration timeout =
                configuration.modelTimeout().compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : configuration.modelTimeout();
        HttpClient client = HttpClient
            .newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_2)
            .build();
        boolean credentialOnly = configuration.provider() == ProductHostConfiguration.Provider.ZHIPU;
        boolean officialDeepSeekCatalog = configuration.provider() == ProductHostConfiguration.Provider.DEEPSEEK
                && (configuration.baseUrl().isEmpty()
                || configuration.baseUrl().filter(ProductModelFactory::officialDeepSeekEndpoint).isPresent());
        URI endpoint = credentialOnly
                ? filesEndpoint(configuration.baseUrl().orElse(defaultBaseUrl))
                : modelsEndpoint(configuration.baseUrl().orElse(defaultBaseUrl));
        HttpRequest request = HttpRequest
            .newBuilder(endpoint)
            .timeout(timeout)
            .header("Authorization", "Bearer " + configuration.apiKey())
            .header("Accept", "application/json")
            .GET()
            .build();
        AppProtocol.ProviderConnectionStatus status;
        BoundedBody body = new BoundedBody();
        CompletableFuture<HttpResponse<byte[]>> exchange = client.sendAsync(request, ignored -> body);
        try {
            HttpResponse<byte[]> response = exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            status = status(response, response.body(), configuration.model(), credentialOnly, officialDeepSeekCatalog);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Provider status check was interrupted", interrupted);
        } catch (ExecutionException | TimeoutException unavailable) {
            status = AppProtocol.ProviderConnectionStatus.UNREACHABLE;
        } finally {
            body.cancel();
            exchange.cancel(true);
        }
        return new AppProtocol.ProviderStatusResult(configuration.provider().id(), configuration.model(), status,
                Instant.now().toString());
    }

    static URI modelsEndpoint(URI baseUrl) {
        String value = baseUrl.toString();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.endsWith("/chat/completions")) {
            value = value.substring(0, value.length() - "/chat/completions".length());
        }
        return URI.create(value + "/models");
    }

    static URI filesEndpoint(URI baseUrl) {
        String value = baseUrl.toString();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.endsWith("/chat/completions")) {
            value = value.substring(0, value.length() - "/chat/completions".length());
        }
        return URI.create(value + "/files");
    }

    private static AppProtocol.ProviderConnectionStatus status(HttpResponse<?> response, byte[] bytes,
            String requiredModel, boolean credentialOnly, boolean officialDeepSeekCatalog) {
        int statusCode = response.statusCode();
        if (statusCode == 401) {
            return AppProtocol.ProviderConnectionStatus.UNAUTHENTICATED;
        }
        if (statusCode == 403) {
            return AppProtocol.ProviderConnectionStatus.PERMISSION_DENIED;
        }
        if (statusCode != 200) {
            return statusCode == 408 || statusCode == 409 || statusCode == 425 || statusCode == 429 || statusCode >= 500
                    ? AppProtocol.ProviderConnectionStatus.PROVIDER_UNAVAILABLE
                    : AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE;
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        if (!contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            return AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE;
        }
        if (bytes.length > MAX_RESPONSE_BYTES) {
            return AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE;
        }
        try {
            JsonNode root = JSON.readTree(bytes);
            if (credentialOnly) {
                return root != null && root.isObject() && !root.has("error")
                        && "list".equals(root.path("object").asString("")) && root.path("data").isArray()
                        ? AppProtocol.ProviderConnectionStatus.READY
                        : AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE;
            }
            JsonNode object = root == null ? null : root.get("object");
            JsonNode data = root == null ? null : root.get("data");
            if (root == null || !root.isObject() || object == null || !object.isString()
                    || !"list".equals(object.stringValue()) || data == null || !data.isArray()
                    || data.size() > MAX_MODELS) {
                return AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE;
            }
            Set<String> models = new HashSet<>();
            for (JsonNode candidate : data) {
                JsonNode id = candidate == null ? null : candidate.get("id");
                if (candidate == null || !candidate.isObject() || id == null || !id.isString()
                        || id.stringValue().isBlank() || id.stringValue().length() > 256
                        || !models.add(id.stringValue())) {
                    return AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE;
                }
            }
            return modelAvailable(models, requiredModel, officialDeepSeekCatalog)
                    ? AppProtocol.ProviderConnectionStatus.READY
                    : AppProtocol.ProviderConnectionStatus.MODEL_UNAVAILABLE;
        } catch (RuntimeException invalid) {
            return AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE;
        }
    }

    /**
     * Completes only after body consumption and cancels the actual HTTP subscription on deadline or overflow.
     */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private boolean cancelled;

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public synchronized void onSubscribe(Flow.Subscription value) {
            if (cancelled || subscription != null) {
                value.cancel();
                return;
            }
            subscription = value;
            value.request(1);
        }

        @Override
        public synchronized void onNext(List<ByteBuffer> buffers) {
            if (cancelled) {
                return;
            }
            for (ByteBuffer buffer : buffers) {
                int count = Math.min(buffer.remaining(), MAX_RESPONSE_BYTES + 1 - bytes.size());
                byte[] chunk = new byte[count];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
                if (bytes.size() > MAX_RESPONSE_BYTES) {
                    result.complete(bytes.toByteArray());
                    cancel();
                    return;
                }
            }
            subscription.request(1);
        }

        @Override
        public synchronized void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public synchronized void onComplete() {
            result.complete(bytes.toByteArray());
        }

        synchronized void cancel() {
            cancelled = true;
            if (subscription != null) {
                subscription.cancel();
            }
            result.cancel(false);
        }
    }

    static boolean modelAvailable(Set<String> models, String requiredModel, boolean officialDeepSeekCatalog) {
        if (models.contains(requiredModel)) {
            return true;
        }
        return officialDeepSeekCatalog && "deepseek-v4-flash".equals(requiredModel) && models.contains("deepseek-flash");
    }
}
