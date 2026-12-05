package io.github.ohyusu.longo.websearch.deepseek;

import java.util.concurrent.ExecutionException;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebSearchBackend;
import io.github.ohyusu.longo.websearch.WebSearchCapabilities;
import io.github.ohyusu.longo.websearch.WebSearchContext;
import io.github.ohyusu.longo.websearch.WebSearchException;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchFailureKind;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * First-party DeepSeek web-search adapter over the Anthropic-compatible Messages API.
 *
 * <p>Each invocation dispatches at most one HTTP request and permits exactly one provider-side
 * {@code web_search_20250305} use. It never retries or fails over. The supplied query is sent only
 * to the configured endpoint. Redirects are rejected; the default client never follows them.</p>
 */
public final class DeepSeekWebSearchBackend implements WebSearchBackend {
    /**
     * Stable adapter identity.
     */
    public static final String ADAPTER_ID = "deepseek-native-web-search";
    /**
     * Official DeepSeek Anthropic Messages endpoint.
     */
    public static final URI DEFAULT_ENDPOINT = URI.create("https://api.deepseek.com/anthropic/v1/messages");
    /**
     * Default DeepSeek search-capable model.
     */
    public static final String DEFAULT_MODEL = "deepseek-v4-flash";
    /**
     * Anthropic protocol version supported by the adapter.
     */
    public static final String DEFAULT_API_VERSION = "2023-06-01";
    private static final int DEFAULT_MAX_TOKENS = 4_096;
    private static final int MAX_RESPONSE_BYTES = 4 * 1_024 * 1_024;
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private final HttpClient client;
    private final String apiKey;
    private final URI endpoint;
    private final String model;
    private final String apiVersion;
    private final int maxTokens;
    private final Clock clock;
    private final WebAdapterIdentity identity;

    private DeepSeekWebSearchBackend(Builder builder) {
        client = builder.client == null
                ? HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
                : builder.client;
        if (client.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("DeepSeek web-search HttpClient must disable redirects");
        }
        if (client.authenticator().isPresent() || client.cookieHandler().isPresent()) {
            throw new IllegalArgumentException("DeepSeek web-search HttpClient must not carry ambient credentials");
        }
        apiKey = requireSecret(builder.apiKey);
        endpoint = requireEndpoint(builder.endpoint);
        model = requireText(builder.model, "model", 256);
        apiVersion = requireText(builder.apiVersion, "apiVersion", 64);
        maxTokens = requirePositive(builder.maxTokens, "maxTokens", 131_072);
        clock = Objects.requireNonNull(builder.clock, "clock");
        identity = new WebAdapterIdentity(ADAPTER_ID,
                "anthropic-web-search-20250305-v2:" + digest(
                        endpoint + "\n" + model + "\n" + apiVersion + "\n" + maxTokens));
    }

    /**
     * Starts a builder using an explicit credential. The adapter never reads environment variables.
     *
     * @param apiKey DeepSeek API key supplied by the Host credential plane
     * @return new builder
     */
    public static Builder builder(String apiKey) {
        return new Builder(apiKey);
    }

    @Override
    public WebAdapterIdentity identity() {
        return identity;
    }

    @Override
    public WebSearchCapabilities capabilities() {
        return WebSearchCapabilities.basic(20);
    }

    @Override
    public CompletionStage<WebSearchResponse> search(WebSearchRequest request, WebSearchContext context) {
        WebSearchRequest exactRequest = Objects.requireNonNull(request, "request");
        WebSearchContext exactContext = Objects.requireNonNull(context, "context");
        exactContext.cancellationToken().throwIfCancellationRequested();
        if (!exactRequest.allowedDomains().isEmpty() || exactRequest.publishedAfter().isPresent()
                || exactRequest.maxResults() > capabilities().maxResults()) {
            return CompletableFuture.failedFuture(new WebSearchException(
                    WebSearchFailureKind.KNOWN_FAILURE, "web.deepseek-request-unsupported",
                    "Requested web-search constraints are not supported by this adapter"));
        }
        Duration remaining = Duration.between(clock.instant(), exactContext.deadline());
        if (remaining.isZero() || remaining.isNegative()) {
            return CompletableFuture.failedFuture(
                    new AgentCancellationException("DeepSeek web search deadline elapsed before dispatch"));
        }

        byte[] requestBody;
        try {
            requestBody = JSON.writeValueAsBytes(requestBody(exactRequest));
        } catch (JacksonException impossible) {
            return CompletableFuture.failedFuture(
                    new WebSearchException(WebSearchFailureKind.KNOWN_FAILURE, "web.deepseek-request-encoding",
                            "DeepSeek search request could not be encoded", impossible, Optional.empty()));
        }
        HttpRequest httpRequest = HttpRequest
            .newBuilder(endpoint)
            .timeout(remaining)
            .header("x-api-key", apiKey)
            .header("anthropic-version", apiVersion)
            .header("content-type", "application/json")
            .header("accept", "application/json")
            .header("user-agent", "longo-web-search-deepseek/0.1")
            .POST(HttpRequest.BodyPublishers.ofByteArray(requestBody))
            .build();

        CompletableFuture<HttpResponse<byte[]>> dispatched;
        try {
            exactContext.cancellationToken().throwIfCancellationRequested();
            dispatched = client.sendAsync(httpRequest, responseInfo -> new BoundedBodySubscriber(responseInfo,
                    exactContext));
        } catch (RuntimeException beforeDispatch) {
            return CompletableFuture.failedFuture(
                    new WebSearchException(WebSearchFailureKind.KNOWN_FAILURE, "web.deepseek-dispatch-rejected",
                            "DeepSeek search could not be dispatched", beforeDispatch, Optional.empty()));
        }
        CompletableFuture<WebSearchResponse> result = new CompletableFuture<>();
        CompletableFuture<WebSearchResponse> delivered = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (!result.cancel(mayInterruptIfRunning)) {
                    return false;
                }
                dispatched.cancel(true);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        result.whenComplete((response, failure) -> {
            if (failure != null) {
                dispatched.cancel(true);
            }
            // Only consumer cancellation can cancel this private result; that caller publishes it.
            if (result.isCancelled()) {
                return;
            }
            Throwable publishedFailure = failure instanceof TimeoutException ? uncertainFailure(failure) : failure;
            CompletableFuture.runAsync(() -> {
                if (publishedFailure == null) {
                    delivered.complete(response);
                } else {
                    delivered.completeExceptionally(publishedFailure);
                }
            });
        });
        Duration left = Duration.between(clock.instant(), exactContext.deadline());
        long nanos;
        if (left.isNegative() || left.isZero()) {
            nanos = 0;
        } else {
            try {
                nanos = left.toNanos();
            } catch (ArithmeticException distantDeadline) {
                nanos = Long.MAX_VALUE;
            }
        }
        result.orTimeout(nanos, TimeUnit.NANOSECONDS);
        dispatched.whenComplete((response, failure) -> complete(result, response, failure, exactRequest, exactContext));
        return delivered;
    }

    private void complete(CompletableFuture<WebSearchResponse> target, HttpResponse<byte[]> response, Throwable failure,
            WebSearchRequest request, WebSearchContext context) {
        if (failure != null) {
            target.completeExceptionally(uncertainFailure(failure));
            return;
        }
        if (response == null) {
            target.completeExceptionally(
                    new WebSearchException(WebSearchFailureKind.UNKNOWN, "web.deepseek-empty-http-response",
                            "DeepSeek search returned no HTTP response"));
            return;
        }
        try {
            byte[] bytes = Objects.requireNonNull(response.body(), "DeepSeek response body");
            Optional<String> requestId = providerRequestId(response, bytes);
            if (!response.uri().equals(endpoint)) {
                throw new WebSearchException(WebSearchFailureKind.UNKNOWN, "web.deepseek-redirected",
                        "DeepSeek search endpoint redirected unexpectedly", null, requestId);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw httpFailure(response.statusCode(), requestId);
            }
            context.cancellationToken().throwIfCancellationRequested();
            WebSearchResponse mapped =
                    DeepSeekSearchResponseMapper.map(bytes, request.maxResults(), clock.instant(), requestId);
            if (mapped.executionMode() != WebSearchExecutionMode.LIVE) {
                throw new IllegalStateException("DeepSeek mapper must report LIVE execution");
            }
            target.complete(mapped);
        } catch (AgentCancellationException cancelled) {
            target.completeExceptionally(cancelled);
        } catch (WebSearchException exact) {
            target.completeExceptionally(exact);
        } catch (RuntimeException invalid) {
            target.completeExceptionally(
                    new WebSearchException(WebSearchFailureKind.UNKNOWN, "web.deepseek-response-invalid",
                            "DeepSeek returned an unprocessable search response", invalid, responseId(response)));
        }
    }

    private Map<String, Object> requestBody(WebSearchRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.put("messages",
                List.of(Map.of("role", "user", "content",
                        List.of(Map.of("type", "text", "text",
                                "Perform exactly one web search for this query and return citeable sources: " + request.query())))));
        body.put("tools", List.of(Map.of("type", "web_search_20250305", "name", "web_search", "max_uses", 1)));
        return body;
    }

    private static WebSearchException httpFailure(int status, Optional<String> requestId) {
        // Error bodies can echo the API credential or the private search query.
        String diagnostic = "DeepSeek search failed with HTTP " + status;
        WebSearchFailureKind kind =
                isDefinitelyRejected(status) ? WebSearchFailureKind.KNOWN_FAILURE : WebSearchFailureKind.UNKNOWN;
        return new WebSearchException(kind, "web.deepseek-http-" + status, diagnostic, null, requestId);
    }

    private static boolean isDefinitelyRejected(int status) {
        return status == 400 || status == 401 || status == 403 || status == 404 || status == 405 || status == 413
                || status == 415 || status == 422;
    }

    private static Optional<String> providerRequestId(HttpResponse<?> response, byte[] body) {
        Optional<String> bodyId = DeepSeekSearchResponseMapper.responseId(body);
        return bodyId.isPresent() ? bodyId : responseId(response);
    }

    private static Optional<String> responseId(HttpResponse<?> response) {
        return response
            .headers()
            .firstValue("x-request-id")
            .filter(value -> !value.isBlank() && value.length() <= 512);
    }

    private static WebSearchException uncertainFailure(Throwable failure) {
        Throwable exact = unwrap(failure);
        return new WebSearchException(WebSearchFailureKind.UNKNOWN, "web.deepseek-outcome-unknown",
                "DeepSeek search outcome or charging cannot be proven after dispatch", exact, Optional.empty());
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable exact = failure;
        while ((exact instanceof CompletionException || exact instanceof ExecutionException)
                && exact.getCause() != null) {
            exact = exact.getCause();
        }
        return exact;
    }

    private static URI requireEndpoint(URI value) {
        URI endpoint = Objects.requireNonNull(value, "endpoint").normalize();
        String scheme = endpoint.getScheme();
        String host = endpoint.getHost();
        boolean loopbackHttp = "http".equalsIgnoreCase(scheme) && isLoopback(host);
        if (!("https".equalsIgnoreCase(scheme) || loopbackHttp) || host == null || endpoint.getUserInfo() != null
                || endpoint.getFragment() != null) {
            throw new IllegalArgumentException("endpoint must use HTTPS without user information or fragments");
        }
        return endpoint;
    }

    private static boolean isLoopback(String host) {
        if (host == null) {
            return false;
        }
        String exact = host.toLowerCase(Locale.ROOT);
        return exact.equals("localhost") || exact.equals("127.0.0.1") || exact.equals("::1")
                || exact.equals("0:0:0:0:0:0:0:1");
    }

    private static String requireSecret(String value) {
        if (value == null || value.isBlank() || value.length() > 8_192) {
            throw new IllegalArgumentException("apiKey must be non-blank and at most 8192 characters");
        }
        return value;
    }

    private static String requireText(String value, String name, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum) {
            throw new IllegalArgumentException(name + " must be non-blank and at most " + maximum + " characters");
        }
        return value.trim();
    }

    private static int requirePositive(int value, String name, int maximum) {
        if (value < 1 || value > maximum) {
            throw new IllegalArgumentException(name + " must be in the interval [1, " + maximum + "]");
        }
        return value;
    }

    private static String digest(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            digest.update(bytes);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final long declaredBytes;
        private final WebSearchContext context;
        private Flow.Subscription subscription;

        private BoundedBodySubscriber(HttpResponse.ResponseInfo response, WebSearchContext context) {
            declaredBytes = response.headers().firstValueAsLong("content-length").orElse(-1L);
            this.context = context;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            if (subscription != null) {
                value.cancel();
                return;
            }
            subscription = Objects.requireNonNull(value, "value");
            if (declaredBytes > MAX_RESPONSE_BYTES) {
                fail(new IOException("DeepSeek response exceeds the 4 MiB byte bound"));
                return;
            }
            requestNext();
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) {
                return;
            }
            try {
                context.cancellationToken().throwIfCancellationRequested();
                for (ByteBuffer buffer : buffers) {
                    int remaining = buffer.remaining();
                    if ((long) bytes.size() + remaining > MAX_RESPONSE_BYTES) {
                        throw new IOException("DeepSeek response exceeds the 4 MiB byte bound");
                    }
                    byte[] chunk = new byte[remaining];
                    buffer.get(chunk);
                    bytes.write(chunk);
                }
                requestNext();
            } catch (IOException | RuntimeException failure) {
                fail(failure);
            }
        }

        @Override
        public void onError(Throwable failure) {
            body.completeExceptionally(Objects.requireNonNull(failure, "failure"));
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toByteArray());
        }

        private void requestNext() {
            if (!body.isDone()) {
                subscription.request(1);
            }
        }

        private void fail(Throwable failure) {
            subscription.cancel();
            body.completeExceptionally(failure);
        }
    }

    /**
     * Builder for one explicit DeepSeek endpoint/model configuration.
     */
    public static final class Builder {
        private final String apiKey;
        private HttpClient client;
        private URI endpoint = DEFAULT_ENDPOINT;
        private String model = DEFAULT_MODEL;
        private String apiVersion = DEFAULT_API_VERSION;
        private int maxTokens = DEFAULT_MAX_TOKENS;
        private Clock clock = Clock.systemUTC();

        private Builder(String apiKey) {
            this.apiKey = apiKey;
        }

        /**
         * @param value borrowed client configured without redirects or ambient credentials
         * @return this builder
         */
        public Builder client(HttpClient value) {
            client = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * @param value exact Messages endpoint
         * @return this builder
         */
        public Builder endpoint(URI value) {
            endpoint = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * @param value exact DeepSeek model
         * @return this builder
         */
        public Builder model(String value) {
            model = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * @param value Anthropic protocol version header
         * @return this builder
         */
        public Builder apiVersion(String value) {
            apiVersion = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * @param value maximum auxiliary response tokens
         * @return this builder
         */
        public Builder maxTokens(int value) {
            maxTokens = value;
            return this;
        }

        /**
         * @param value observation clock
         * @return this builder
         */
        public Builder clock(Clock value) {
            clock = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * @return immutable DeepSeek web-search adapter
         */
        public DeepSeekWebSearchBackend build() {
            return new DeepSeekWebSearchBackend(this);
        }
    }
}
