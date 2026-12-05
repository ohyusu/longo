package io.github.ohyusu.longo.deepseek;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;

/** Public generation lifecycle with controlled HTTP completion and actual bounded worker handoffs. */
class DeepSeekCallLifecycleTest {
    private static final int LIMIT = 9;
    private static final byte[] SSE = ("data: {\"id\":\"lifecycle\",\"model\":\"deepseek-v4-flash\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}\n\ndata: [DONE]\n\n")
            .getBytes(StandardCharsets.UTF_8);
    private static final ModelRequest REQUEST = new ModelRequest(
            List.of(AgentMessage.user(MessageId.of("lifecycle-user"), "inspect")), List.of(), Map.of());

    @Test
    void completedResultsKeepNineSlotsUntilOwnedBodiesFinishClosing() throws Exception {
        CountDownLatch closing = new CountDownLatch(LIMIT);
        CountDownLatch release = new CountDownLatch(1);
        StubClient client = new StubClient(i -> i <= LIMIT ? new CloseGateBody(closing, release) : new TrackingBody(), false);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofSeconds(20));
        try {
            List<CompletableFuture<ModelResponse>> calls = batch(model);
            assertSuccess(calls);
            assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(slots(model)).as("logical completion is not parser/body exit").isZero();
            assertThat(active(model)).hasSize(LIMIT);
            assertCapacity(call(model));
            assertThat(client.requests.get()).as("capacity rejection happens before HTTP dispatch").isEqualTo(LIMIT);
            release.countDown();
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
            assertThat(call(model).get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("done");
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
        } finally {
            release.countDown();
            model.close();
        }
    }

    @Test
    void completionReentryCannotDispatchWhileAllNineParsersStillOwnTheirCalls() throws Exception {
        CountDownLatch closing = new CountDownLatch(LIMIT);
        CountDownLatch release = new CountDownLatch(1);
        StubClient client = new StubClient(i -> new CloseGateBody(closing, release), true);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofSeconds(20));
        AtomicReference<CompletableFuture<ModelResponse>> reentered = new AtomicReference<>();
        try {
            List<CompletableFuture<ModelResponse>> calls = batch(model);
            calls.get(0).whenComplete((value, error) -> reentered.set(call(model)));
            client.completeAll();
            assertSuccess(calls);
            assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
            await(() -> reentered.get() != null);
            assertCapacity(reentered.get());
            assertThat(client.requests.get()).isEqualTo(LIMIT);
            assertThat(slots(model)).isZero();
            release.countDown();
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
        } finally {
            release.countDown();
            model.close();
        }
    }

    @Test
    void nineWarmWorkersCanHandOffTheNextNineAdmittedResponsesWithoutRejection() throws Exception {
        StubClient client = new StubClient(i -> new TrackingBody(), false);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofSeconds(20));
        ExitGateExecutor executor = gateExecutor(model);
        try {
            assertSuccess(batch(model));
            assertThat(executor.firstNineExited.await(5, TimeUnit.SECONDS)).isTrue();
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
            List<CompletableFuture<ModelResponse>> next = batch(model);
            assertThat(client.requests.get()).isEqualTo(2 * LIMIT);
            assertThat(next).allMatch(future -> !future.isDone());
            assertThat(executor.getQueue()).hasSize(LIMIT);
            assertThat(slots(model)).isZero();
            executor.releaseExits.countDown();
            assertSuccess(next);
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
        } finally {
            executor.releaseExits.countDown();
            model.close();
        }
    }

    @Test
    void cancellingQueuedCallsAndClosingReturnsEveryOwnedSlotExactlyOnce() throws Exception {
        StubClient client = new StubClient(i -> new TrackingBody(), false);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofSeconds(20));
        ExitGateExecutor executor = gateExecutor(model);
        try {
            assertSuccess(batch(model));
            assertThat(executor.firstNineExited.await(5, TimeUnit.SECONDS)).isTrue();
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
            List<CompletableFuture<ModelResponse>> queued = batch(model);
            assertThat(executor.getQueue()).hasSize(LIMIT);
            queued.forEach(future -> future.cancel(false));
            // A removed task can release ownership; an enqueued task must retain it until run/discard.
            assertThat(slots(model) + executor.getQueue().size()).isEqualTo(LIMIT);
            model.close();
            assertThat(executor.isTerminated()).isTrue();
            assertThat(queued).allMatch(CompletableFuture::isCancelled);
            assertThat(active(model)).isEmpty();
            assertThat(slots(model)).isEqualTo(LIMIT);
            assertThat(client.bodies).allMatch(body -> ((TrackingBody) body).closed.get());
            model.close();
            assertThat(slots(model)).as("idempotent close cannot over-release").isEqualTo(LIMIT);
        } finally {
            executor.releaseExits.countDown();
            model.close();
        }
    }

    @Test
    void aCancelledCallClosesALateHttpBodyWithoutStartingAParserOrReleasingTwice() throws Exception {
        TrackingBody body = new TrackingBody();
        StubClient client = new StubClient(i -> body, true);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofSeconds(20));
        try {
            CompletableFuture<ModelResponse> result = call(model);
            assertThat(result.cancel(false)).isTrue();
            assertThat(slots(model)).isBetween(0, LIMIT);
            client.completeAll();
            await(() -> body.closed.get() && slots(model) == LIMIT && active(model).isEmpty());
            assertThat(body.reads.get()).as("cancelled HTTP completion cannot enter the parser").isZero();
            assertThat(result).isCancelled();
            result.cancel(false);
            assertThat(slots(model)).isEqualTo(LIMIT);
        } finally {
            model.close();
        }
    }

    @Test
    void idleTimeoutKeepsItsSlotUntilTheOwnedReaderActuallyExits() throws Exception {
        ReadGateBody body = new ReadGateBody();
        StubClient client = new StubClient(i -> body, false);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofMillis(100));
        try {
            CompletableFuture<ModelResponse> result = call(model);
            assertThat(body.reading.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(ModelExecutionException.class);
            assertThat(body.closed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(slots(model)).as("best-effort body close has not made this reader exit").isEqualTo(LIMIT - 1);
            result.cancel(false);
            assertThat(slots(model)).isEqualTo(LIMIT - 1);
            body.releaseRead.countDown();
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
            model.close();
            assertThat(slots(model)).isEqualTo(LIMIT);
        } finally {
            body.releaseRead.countDown();
            model.close();
        }
    }

    @Test
    void synchronousSendFailureAndFailedHttpFutureReleaseOwnershipAndAllowReuse() throws Exception {
        StubClient client = new StubClient(i -> new TrackingBody(), true);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofSeconds(20));
        try {
            client.dispatchFailure.set(new IllegalStateException("synthetic dispatch failure"));
            assertUnknown(call(model));
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
            CompletableFuture<ModelResponse> failedTransport = call(model);
            client.failAll(new IOException("synthetic transport failure"));
            assertUnknown(failedTransport);
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
            CompletableFuture<ModelResponse> next = call(model);
            client.completeAll();
            assertThat(next.get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("done");
            await(() -> slots(model) == LIMIT && active(model).isEmpty());
            assertThat(client.requests.get()).isEqualTo(3);
        } finally {
            model.close();
        }
    }

    @Test
    void closeFromOwnedCompletionCannotClaimItsOwnExitAndExternalCloseCanRetry() throws Exception {
        StubClient client = new StubClient(i -> new TrackingBody(), true);
        DeepSeekChatCompletionsModel model = model(client, Duration.ofSeconds(20));
        CountDownLatch callbackExited = new CountDownLatch(1);
        AtomicReference<Throwable> unconfirmed = new AtomicReference<>();
        try {
            CompletableFuture<ModelResponse> result = call(model);
            result.whenComplete((response, failure) -> {
                try {
                    model.close();
                } catch (Throwable unconfirmedStop) {
                    unconfirmed.set(unconfirmedStop);
                } finally {
                    callbackExited.countDown();
                }
            });
            client.completeAll();
            // A thread waiting on the result can execute its synchronous completion callback.
            assertThat(callbackExited.await(16, TimeUnit.SECONDS)).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("done");
            assertThat(unconfirmed.get()).as("an owned callback cannot confirm its own delivery has exited")
                    .isInstanceOf(IllegalStateException.class);
            model.close();
            assertThat(active(model)).isEmpty();
            assertThat(slots(model)).isEqualTo(LIMIT);
            assertThat(((ThreadPoolExecutor) field("parserExecutor").get(model)).isTerminated()).isTrue();
            assertThat(((ThreadPoolExecutor) field("deliveryExecutor").get(model)).isTerminated()).isTrue();
        } finally {
            model.close();
        }
    }

    private static DeepSeekChatCompletionsModel model(StubClient client, Duration idle) throws Exception {
        DeepSeekChatCompletionsModel model = new DeepSeekChatCompletionsModel(
                URI.create("http://127.0.0.1:1"), "non-secret-test-key", "deepseek-v4-flash", 4_096,
                true, DeepSeekReasoningEffort.LOW, Duration.ofSeconds(20), idle);
        field("client").set(model, client);
        return model;
    }

    private static CompletableFuture<ModelResponse> call(DeepSeekChatCompletionsModel model) {
        return model.generate(REQUEST, new ModelCallContext(RunId.of("lifecycle-run"), TurnId.of("lifecycle-turn"),
                Instant.now().plusSeconds(30), () -> false), ignored -> {}).toCompletableFuture();
    }

    private static List<CompletableFuture<ModelResponse>> batch(DeepSeekChatCompletionsModel model) {
        List<CompletableFuture<ModelResponse>> results = new ArrayList<>();
        for (int i = 0; i < LIMIT; i++) results.add(call(model));
        return results;
    }

    private static void assertSuccess(List<CompletableFuture<ModelResponse>> calls) throws Exception {
        for (CompletableFuture<ModelResponse> call : calls) {
            assertThat(call.get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("done");
        }
    }

    private static void assertCapacity(CompletableFuture<ModelResponse> call) {
        assertThatThrownBy(call::join).cause().isInstanceOfSatisfying(ModelExecutionException.class, failure -> {
            assertThat(failure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
            assertThat(failure.errorCode()).isEqualTo("DEEPSEEK_CAPACITY");
        });
    }

    private static void assertUnknown(CompletableFuture<ModelResponse> call) {
        assertThatThrownBy(call::join).cause().isInstanceOfSatisfying(ModelExecutionException.class,
                failure -> assertThat(failure.kind()).isEqualTo(ModelFailureKind.UNKNOWN));
    }

    private static int slots(DeepSeekChatCompletionsModel model) {
        try { return ((Semaphore) field("callSlots").get(model)).availablePermits(); }
        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    @SuppressWarnings("unchecked")
    private static Set<Object> active(DeepSeekChatCompletionsModel model) {
        try { return (Set<Object>) field("activeCalls").get(model); }
        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field value = DeepSeekChatCompletionsModel.class.getDeclaredField(name);
        value.setAccessible(true);
        return value;
    }

    private static ExitGateExecutor gateExecutor(DeepSeekChatCompletionsModel model) throws Exception {
        ThreadPoolExecutor original = (ThreadPoolExecutor) field("parserExecutor").get(model);
        int queueCapacity = original.getQueue().size() + original.getQueue().remainingCapacity();
        assertThat(original.getMaximumPoolSize()).isEqualTo(LIMIT);
        original.shutdownNow();
        assertThat(original.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        ExitGateExecutor replacement = new ExitGateExecutor(queueCapacity);
        field("parserExecutor").set(model, replacement);
        return replacement;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(1);
        assertThat(condition.getAsBoolean()).as("bounded lifecycle transition").isTrue();
    }

    private static void gate(CountDownLatch release) throws IOException {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("test gate did not release");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("test gate interrupted", interrupted);
        }
    }

    private static final class ExitGateExecutor extends ThreadPoolExecutor {
        private final CountDownLatch firstNineExited = new CountDownLatch(LIMIT);
        private final CountDownLatch releaseExits = new CountDownLatch(1);
        private final AtomicInteger exited = new AtomicInteger();
        ExitGateExecutor(int queueCapacity) {
            super(LIMIT, LIMIT, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queueCapacity), task -> {
                Thread thread = new Thread(task, "deepseek-lifecycle-test");
                thread.setDaemon(true);
                return thread;
            }, new AbortPolicy());
        }
        @Override protected void afterExecute(Runnable task, Throwable failure) {
            if (exited.incrementAndGet() <= LIMIT) {
                firstNineExited.countDown();
                try { releaseExits.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private static class TrackingBody extends ByteArrayInputStream {
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger reads = new AtomicInteger();
        TrackingBody() { super(SSE); }
        @Override public synchronized int read(byte[] bytes, int off, int len) {
            reads.incrementAndGet();
            return super.read(bytes, off, len);
        }
        @Override public void close() throws IOException { closed.set(true); super.close(); }
    }

    private static final class CloseGateBody extends TrackingBody {
        private final CountDownLatch closing;
        private final CountDownLatch release;
        CloseGateBody(CountDownLatch closing, CountDownLatch release) { this.closing = closing; this.release = release; }
        @Override public void close() throws IOException {
            closing.countDown();
            gate(release);
            super.close();
        }
    }

    private static final class ReadGateBody extends InputStream {
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch releaseRead = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        @Override public int read() throws IOException {
            reading.countDown();
            gate(releaseRead);
            return -1;
        }
        @Override public void close() { closed.countDown(); }
    }

    private static final class StubClient extends HttpClient {
        final AtomicInteger requests = new AtomicInteger();
        final AtomicReference<RuntimeException> dispatchFailure = new AtomicReference<>();
        final List<InputStream> bodies = new CopyOnWriteArrayList<>();
        private final List<Pending> pending = new CopyOnWriteArrayList<>();
        private final IntFunction<InputStream> factory;
        private final boolean delayed;
        StubClient(IntFunction<InputStream> factory, boolean delayed) { this.factory = factory; this.delayed = delayed; }
        @Override @SuppressWarnings("unchecked")
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            int number = requests.incrementAndGet();
            RuntimeException immediateFailure = dispatchFailure.getAndSet(null);
            if (immediateFailure != null) throw immediateFailure;
            InputStream body = factory.apply(number);
            bodies.add(body);
            // A transport may lose cancellation; the public call must still dispose of a late body.
            CompletableFuture<HttpResponse<InputStream>> response = new CompletableFuture<>() {
                @Override public boolean cancel(boolean mayInterruptIfRunning) { return false; }
            };
            pending.add(new Pending(response, new Response(request, body)));
            if (!delayed) response.complete(new Response(request, body));
            return (CompletableFuture<HttpResponse<T>>) (CompletableFuture<?>) response;
        }
        void completeAll() { pending.forEach(value -> value.future.complete(value.response)); }
        void failAll(Throwable failure) { pending.forEach(value -> value.future.completeExceptionally(failure)); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> push) { throw new UnsupportedOperationException(); }
        @Override public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) { throw new UnsupportedOperationException(); }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { throw new UnsupportedOperationException(); }
        @Override public SSLParameters sslParameters() { return new SSLParameters(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
    }

    private record Pending(CompletableFuture<HttpResponse<InputStream>> future, Response response) {}
    private record Response(HttpRequest request, InputStream body) implements HttpResponse<InputStream> {
        @Override public int statusCode() { return 200; }
        @Override public Optional<HttpResponse<InputStream>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of("Content-Type", List.of("text/event-stream")), (a, b) -> true); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
}
