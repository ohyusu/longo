package io.github.ohyusu.longo.product.provider.anthropic;

import com.anthropic.backends.AnthropicBackend;
import com.anthropic.client.AnthropicClientAsync;
import com.anthropic.client.AnthropicClientAsyncImpl;
import com.anthropic.client.okhttp.OkHttpClient;
import com.anthropic.core.ClientOptions;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.http.HttpClient;
import com.anthropic.core.http.HttpRequest;
import com.anthropic.core.http.HttpRequestBody;
import com.anthropic.core.http.HttpResponse;
import java.io.OutputStream;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns one SDK transport rather than Spring AI's independently retrying HTTP layer. */
final class SingleDispatchAnthropicClient implements HttpClient {
    private final HttpClient delegate;

    private SingleDispatchAnthropicClient(HttpClient delegate) {
        this.delegate = delegate;
    }

    static AnthropicClientAsync create(String baseUrl, String apiKey, Duration timeout) {
        var backend = AnthropicBackend.builder().baseUrl(baseUrl).apiKey(apiKey).build();
        HttpClient raw = OkHttpClient.builder().backend(backend).timeout(timeout).build();
        try {
            var options = ClientOptions.builder().baseUrl(backend.baseUrl())
                    .maxRetries(0).timeout(timeout).openTelemetry(false);
            backend.applyCredentials(raw, options);
            return new AnthropicClientAsyncImpl(options.httpClient(new SingleDispatchAnthropicClient(raw)).build());
        } catch (RuntimeException | Error failure) {
            try {
                raw.close();
            } catch (RuntimeException | Error closeFailure) {
                if (closeFailure != failure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        }
    }

    @Override
    public HttpResponse execute(HttpRequest request, RequestOptions options) {
        return delegate.execute(oneShot(request), options.toBuilder().followRedirects(false).build());
    }

    @Override
    public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions options) {
        return delegate.executeAsync(oneShot(request), options.toBuilder().followRedirects(false).build());
    }

    private static HttpRequest oneShot(HttpRequest request) {
        if (request.body().isEmpty()) {
            return request;
        }
        HttpRequestBody source = request.body().orElseThrow();
        AtomicBoolean written = new AtomicBoolean();
        return request.toBuilder().body(new HttpRequestBody() {
            @Override public String contentType() { return source.contentType(); }
            @Override public long contentLength() { return source.contentLength(); }
            @Override public boolean repeatable() { return false; }
            @Override public void writeTo(OutputStream output) {
                if (!written.compareAndSet(false, true)) {
                    throw new IllegalStateException("Model request body cannot be replayed");
                }
                source.writeTo(output);
            }
            @Override public void close() { source.close(); }
        }).build();
    }

    @Override
    public void close() {
        delegate.close();
    }
}
