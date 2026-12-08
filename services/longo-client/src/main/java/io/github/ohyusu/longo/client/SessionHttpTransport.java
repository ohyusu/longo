package io.github.ohyusu.longo.client;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Shared bounded transport; no command retry, redirect, authority state or business cancellation.
 */
final class SessionHttpTransport {
    // The JDK transport is shared and borrowed by lightweight clients. Closing a client only detaches it.
    private static final HttpClient HTTP = HttpClient
        .newBuilder()
        .connectTimeout(Duration.ofSeconds(30))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
    private final URI authority;
    private final Supplier<String> credentials;
    private final Duration timeout;

    SessionHttpTransport(URI authority, Supplier<String> credentials, Duration timeout) {
        this.authority = checkedAuthority(authority);
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Transport timeout must be positive and at most five minutes");
        }
    }

    HttpResponse<byte[]> exchange(String method, String path, String scope, String key, byte[] body, int maximum)
            throws IOException, InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        CompletableFuture<HttpResponse<byte[]>> source = send(method, path, scope, key, body, maximum);
        try {
            return bounded(source).get();
        } catch (InterruptedException interrupted) {
            source.cancel(true);
            throw interrupted;
        } catch (ExecutionException failure) {
            throw new SessionClientException(SessionClientException.Reason.TRANSPORT, 0, Optional.empty());
        }
    }

    CompletionStage<HttpResponse<byte[]>> exchangeAsync(String method, String path, String scope, String key,
            byte[] body, int maximum) {
        // Caller continuations must not run on the shared deadline thread.
        return bounded(send(method, path, scope, key, body, maximum)).handleAsync((response, failure) -> {
            if (failure instanceof CompletionException completed) {
                throw completed;
            }
            if (failure != null) {
                throw new CompletionException(failure);
            }
            return response;
        }, SessionHttpTransport::deliverCompletion);
    }

    private static void deliverCompletion(Runnable completion) {
        ForkJoinPool.commonPool().execute(() -> {
            // Completing a public future may synchronously run blocking caller code.
            FutureTask<Void> task = new FutureTask<>(completion, null);
            try {
                ForkJoinPool.managedBlock(new ForkJoinPool.ManagedBlocker() {
                    @Override public boolean isReleasable() { return task.isDone(); }
                    @Override public boolean block() { task.run(); return true; }
                });
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                task.run();
            } catch (RejectedExecutionException saturated) {
                // The pool has no spare worker. Deliver on this worker, outside the deadline thread.
                task.run();
            }
        });
    }

    private CompletableFuture<HttpResponse<byte[]>> send(String method, String path, String scope, String key,
            byte[] body, int maximum) {
        return HTTP.sendAsync(request(method, path, scope, key, body), ignored -> new BoundedBody(maximum));
    }

    private CompletableFuture<HttpResponse<byte[]>> bounded(CompletableFuture<HttpResponse<byte[]>> source) {
        // On supported JDKs the request timeout can stop at headers; bound the complete receive.
        return source.copy().orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS).whenComplete((response, failure) -> {
            if (failure != null) {
                source.cancel(true);
            }
        });
    }

    private HttpRequest request(String method, String path, String scope, String key, byte[] body) {
        String credential = Objects.requireNonNull(credentials.get(), "credential");
        if (credential.isBlank() || credential.length() > 8192 || credential
                    .chars()
                    .anyMatch(c -> c <= 32 || c >= 127)) {
            throw new IllegalArgumentException("Invalid Bearer credential");
        }
        HttpRequest.Builder request = HttpRequest
            .newBuilder(authority.resolve(path))
            .timeout(timeout)
            .header("Authorization", "Bearer " + credential)
            .header("Accept", "application/json");
        if (scope != null) {
            request.header("CFA-Command-Scope", scope);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return request
            .method(method,
                    body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
    }

    static String segment(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte octet : value.getBytes(StandardCharsets.UTF_8)) {
            int c = octet & 255;
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_' || c == '.'
                    || c == '~') {
                encoded.append((char) c);
            } else {
                encoded.append('%').append("0123456789ABCDEF".charAt(c >>> 4)).append("0123456789ABCDEF".charAt(c & 15));
            }
        }
        return encoded.toString();
    }

    static URI checkedAuthority(URI uri) {
        Objects.requireNonNull(uri, "authority");
        String host = uri.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()) && loopback)) {
            throw new IllegalArgumentException("A trusted HTTPS authority or loopback HTTP authority is required");
        }
        return uri;
    }

    static boolean exceededResponseLimit(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure instanceof ResponseLimitExceededException;
    }

    private static final class ResponseLimitExceededException extends IOException {
        private static final long serialVersionUID = 1L;

        private ResponseLimitExceededException() {
            super("Response exceeded its byte bound");
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int maximum;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        private BoundedBody(int maximum) {
            this.maximum = maximum;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer item : items) {
                if (item.remaining() > maximum - bytes.size()) {
                    result.completeExceptionally(new ResponseLimitExceededException());
                    subscription.cancel();
                    return;
                }
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
