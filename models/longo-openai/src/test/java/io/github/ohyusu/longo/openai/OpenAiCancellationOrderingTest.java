package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import com.openai.client.OpenAIClientAsync;
import com.openai.core.http.AsyncStreamResponse;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseStreamEvent;
import com.openai.services.async.ResponseServiceAsync;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class OpenAiCancellationOrderingTest {
    @Test
    void cancellationReachesSdkFutureBeforeConsumerCompletionCallback() throws Exception {
        CompletableFuture<Response> transport = new CompletableFuture<>();
        OpenAiResponsesModel model = OpenAiResponsesModel.builder(client(transport, null), "test-model").build();
        assertCancellationBeforeCallback(model, () -> assertThat(transport)
                .as("the original SDK future received cancellation while the consumer remains blocked")
                .isCancelled());
    }

    @Test
    void cancellationClosesStreamBeforeConsumerCompletionCallback() throws Exception {
        StubStream stream = new StubStream();
        OpenAiResponsesModel model = OpenAiResponsesModel.builder(client(null, stream), "test-model")
                .streaming(true).build();
        assertCancellationBeforeCallback(model, () -> assertThat(stream.closed)
                .as("the original SDK stream received close while the consumer remains blocked")
                .isTrue());
        assertThat(stream.closeCalls).hasValue(1);
    }

    @Test
    void completedSdkOutcomeCannotBeCancelledAndDoesNotRequestStop() {
        AtomicInteger cancellations = new AtomicInteger();
        CompletableFuture<Response> transport = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean interrupt) {
                cancellations.incrementAndGet();
                return super.cancel(interrupt);
            }
        };
        OpenAiResponsesModel model = OpenAiResponsesModel.builder(client(transport, null), "test-model").build();
        CompletableFuture<ModelResponse> result = model.generate(request(), context(), ignored -> {})
                .toCompletableFuture();
        transport.completeExceptionally(new IllegalStateException("terminal transport outcome"));
        assertThat(result).isCompletedExceptionally();
        assertThat(result.cancel(true)).isFalse();
        assertThat(result.cancel(true)).isFalse();
        assertThat(cancellations).hasValue(0);
    }

    @Test
    void throwingStreamCloseStillPublishesCancellationWithoutRepeatingStop() {
        StubStream stream = new StubStream();
        stream.closeFailure = new IllegalStateException("host close failed");
        CompletableFuture<ModelResponse> result = OpenAiResponsesModel.builder(client(null, stream), "test-model")
                .streaming(true).build().generate(request(), context(), ignored -> {}).toCompletableFuture();
        assertThat(result.cancel(true)).isTrue();
        assertThat(result).isCancelled();
        assertThat(result.cancel(true)).isTrue();
        assertThat(stream.closeCalls).hasValue(1);
        assertThat(stream.completion).isNotDone();
    }

    @Test
    void repeatedCancellationCannotPublishBeforeTheOriginalStopRequestReturns() throws Exception {
        StubStream stream = new StubStream();
        stream.closeEntered = new CountDownLatch(1);
        stream.releaseClose = new CountDownLatch(1);
        CompletableFuture<ModelResponse> result = OpenAiResponsesModel.builder(client(null, stream), "test-model")
                .streaming(true).build().generate(request(), context(), ignored -> {}).toCompletableFuture();
        CompletableFuture<Boolean> firstCancellation = new CompletableFuture<>();
        Thread first = new Thread(() -> firstCancellation.complete(result.cancel(true)), "openai-test-first-cancel");
        first.setDaemon(true);
        try {
            first.start();
            assertThat(stream.closeEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.cancel(true)).isFalse();
            assertThat(result).as("the second caller cannot publish while the first stop is pending").isNotDone();
            assertThat(stream.closeCalls).hasValue(1);
        } finally {
            stream.releaseClose.countDown();
            first.join(2000);
            assertThat(first.isAlive()).isFalse();
        }
        assertThat(firstCancellation.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(result).isCancelled();
        assertThat(result.cancel(true)).isTrue();
        assertThat(stream.closeCalls).hasValue(1);
    }

    private static void assertCancellationBeforeCallback(OpenAiResponsesModel model, Runnable assertion)
            throws Exception {
        CompletableFuture<ModelResponse> result = model.generate(request(), context(), ignored -> {})
                .toCompletableFuture();
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CompletableFuture<Boolean> cancellation = new CompletableFuture<>();
        result.whenComplete((value, failure) -> {
            callbackEntered.countDown();
            try {
                assertThat(releaseCallback.await(5, TimeUnit.SECONDS)).as("callback released").isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        });
        Thread caller = new Thread(() -> {
            try {
                cancellation.complete(result.cancel(true));
            } catch (Throwable failure) {
                cancellation.completeExceptionally(failure);
            }
        }, "openai-test-cancel");
        caller.setDaemon(true);
        try {
            caller.start();
            assertThat(callbackEntered.await(2, TimeUnit.SECONDS)).as("consumer callback entered").isTrue();
            assertThat(result).isCancelled();
            assertion.run();
        } finally {
            releaseCallback.countDown();
            caller.join(2000);
            assertThat(caller.isAlive()).as("cancellation caller exited").isFalse();
        }
        assertThat(cancellation.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(result.cancel(true)).isTrue();
    }

    private static OpenAIClientAsync client(CompletableFuture<Response> response, StubStream stream) {
        ResponseServiceAsync service = (ResponseServiceAsync) Proxy.newProxyInstance(
                ResponseServiceAsync.class.getClassLoader(), new Class<?>[] {ResponseServiceAsync.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "withOptions" -> proxy;
                    case "create" -> response;
                    case "createStreaming" -> stream;
                    default -> throw new AssertionError("Unexpected SDK method: " + method.getName());
                });
        return (OpenAIClientAsync) Proxy.newProxyInstance(OpenAIClientAsync.class.getClassLoader(),
                new Class<?>[] {OpenAIClientAsync.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("responses")) return service;
                    throw new AssertionError("Unexpected SDK client method: " + method.getName());
                });
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "test")), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30), () -> false);
    }

    private static final class StubStream implements AsyncStreamResponse<ResponseStreamEvent> {
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger closeCalls = new AtomicInteger();
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private RuntimeException closeFailure;
        private CountDownLatch closeEntered;
        private CountDownLatch releaseClose;

        @Override
        public AsyncStreamResponse<ResponseStreamEvent> subscribe(Handler<? super ResponseStreamEvent> handler) {
            return this;
        }

        @Override
        public AsyncStreamResponse<ResponseStreamEvent> subscribe(Handler<? super ResponseStreamEvent> handler,
                Executor executor) {
            return this;
        }

        @Override
        public CompletableFuture<Void> onCompleteFuture() {
            return completion;
        }

        @Override
        public void close() {
            closeCalls.incrementAndGet();
            closed.set(true);
            if (closeEntered != null) {
                closeEntered.countDown();
                try {
                    if (!releaseClose.await(5, TimeUnit.SECONDS)) throw new AssertionError("close was not released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            if (closeFailure != null) throw closeFailure;
            completion.completeExceptionally(new CancellationException("Stream closed"));
        }
    }
}
