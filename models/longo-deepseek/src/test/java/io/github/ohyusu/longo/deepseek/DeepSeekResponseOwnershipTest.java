package io.github.ohyusu.longo.deepseek;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import static org.assertj.core.api.Assertions.assertThat;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;

class DeepSeekResponseOwnershipTest {
    @Test
    void closesLateCompletedResponseWhileCloseWaitsForRegisteredCall() throws Exception {
        completedResponseIsClosed(true);
    }

    @Test
    void closesCompletedResponseWhenDeadlineSchedulingIsRejected() throws Exception {
        completedResponseIsClosed(false);
    }

    private void completedResponseIsClosed(boolean closeDuringSend) throws Exception {
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(
                URI.create("http://127.0.0.1:1"), "non-secret-test-key", "deepseek-v4-flash",
                384_000, true, DeepSeekReasoningEffort.LOW, Duration.ofSeconds(5));
        TrackingBody body = new TrackingBody();
        AtomicReference<CompletableFuture<Void>> closing =
                new AtomicReference<>();
        try {
            // Control only the HTTP completion boundary; exercise the public
            // generate/close lifecycle without a production injection surface.
            Runnable closeWhileSending = () -> {
                // A real other-thread close must await this admitted send/callback. The old
                // same-stack fake close could only pass by overlooking that ownership.
                closing.set(CompletableFuture.runAsync(model::close));
                try {
                    var parser = (ExecutorService) field("parserExecutor").get(model);
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!parser.isShutdown() && System.nanoTime() < end) {
                        Thread.onSpinWait();
                    }
                    assertThat(parser.isShutdown()).isTrue();
                    assertThat(closing.get()).isNotDone();
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError(failure);
                }
            };
            field("client").set(model, new CompletedResponseClient(body, closeDuringSend ? closeWhileSending : () -> {}));
            if (!closeDuringSend) {
                ((ScheduledThreadPoolExecutor) field("deadlineExecutor").get(model)).shutdown();
            }
            var response = model.generate(
                    new ModelRequest(List.of(AgentMessage.user(MessageId.of("ownership-user"), "inspect")),
                            List.of(), Map.of()),
                    new ModelCallContext(RunId.of("ownership-run"), TurnId.of("ownership-turn"),
                            Instant.now().plusSeconds(10), () -> false),
                    ignored -> {}).toCompletableFuture();

            assertThat(response).isCompletedExceptionally();
            assertThat(body.closed).as("a completed HTTP response retains an owned body even after cancellation").isTrue();
            if (closing.get() != null) {
                closing.get().get(5, TimeUnit.SECONDS);
            }
        } finally {
            model.close();
            body.close();
        }
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field field = DeepSeekChatCompletionsModel.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static final class TrackingBody extends ByteArrayInputStream {
        private boolean closed;

        private TrackingBody() {
            super(new byte[0]);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class CompletedResponseClient extends HttpClient {
        private final InputStream body;
        private final Runnable beforeCompletion;

        private CompletedResponseClient(InputStream body, Runnable beforeCompletion) {
            this.body = body;
            this.beforeCompletion = beforeCompletion;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            beforeCompletion.run();
            return CompletableFuture.completedFuture((HttpResponse<T>) new CompletedResponse(request, body));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }

        @Override
        public Optional<Duration> connectTimeout() { return Optional.empty(); }

        @Override
        public Redirect followRedirects() { return Redirect.NEVER; }

        @Override
        public Optional<ProxySelector> proxy() { return Optional.empty(); }

        @Override
        public SSLContext sslContext() { throw new UnsupportedOperationException(); }

        @Override
        public SSLParameters sslParameters() { return new SSLParameters(); }

        @Override
        public Optional<Authenticator> authenticator() { return Optional.empty(); }

        @Override
        public Version version() { return Version.HTTP_1_1; }

        @Override
        public Optional<Executor> executor() { return Optional.empty(); }
    }

    private record CompletedResponse(HttpRequest request, InputStream body) implements HttpResponse<InputStream> {
        @Override
        public int statusCode() { return 200; }

        @Override
        public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }

        @Override
        public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (name, value) -> true); }

        @Override
        public Optional<SSLSession> sslSession() { return Optional.empty(); }

        @Override
        public URI uri() { return request.uri(); }

        @Override
        public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
}
