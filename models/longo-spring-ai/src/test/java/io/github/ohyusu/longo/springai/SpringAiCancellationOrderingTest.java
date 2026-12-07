package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class SpringAiCancellationOrderingTest {
    @Test
    void cancellationClosesQueuedDispatchBeforeConsumerCompletionCallback() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        AtomicReference<Runnable> queued = new AtomicReference<>();
        ChatModel provider = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                providerCalls.incrementAndGet();
                return new ChatResponse(List.of());
            }
        };
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(SpringAiInvocationMode.BLOCKING)
                .executor(task -> assertThat(queued.compareAndSet(null, task)).isTrue()).build();
        assertCancellationBeforeCallback(model, () -> {
            // A permitted executor may drain its queue while the consumer callback is still blocked.
            queued.get().run();
            assertThat(providerCalls).as("cancelled queued work must never enter the provider").hasValue(0);
        });
    }

    @Test
    void cancellationDisposesStreamBeforeConsumerCompletionCallback() throws Exception {
        AtomicBoolean upstreamCancelled = new AtomicBoolean();
        AtomicInteger cancellations = new AtomicInteger();
        ChatModel provider = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("Blocking mode was not requested");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.<ChatResponse>never().doOnCancel(() -> {
                    upstreamCancelled.set(true);
                    cancellations.incrementAndGet();
                });
            }
        };
        SpringAiModel model = SpringAiModel.builder(provider).invocationMode(SpringAiInvocationMode.STREAMING)
                .executor(Runnable::run).build();
        assertCancellationBeforeCallback(model, () -> assertThat(upstreamCancelled)
                .as("the original subscription received cancellation while the consumer remains blocked").isTrue());
        assertThat(cancellations).hasValue(1);
    }

    @Test
    void completedStreamOutcomeCannotBeCancelledOrDisposeUpstream() {
        AtomicInteger cancellations = new AtomicInteger();
        ChatModel provider = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("Blocking mode was not requested");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.<ChatResponse>error(new IllegalStateException("terminal transport outcome"))
                        .doOnCancel(cancellations::incrementAndGet);
            }
        };
        CompletableFuture<ModelResponse> result = SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.STREAMING).executor(Runnable::run).build()
                .generate(request(), context(), ignored -> {}).toCompletableFuture();
        assertThat(result).isCompletedExceptionally();
        assertThat(result.cancel(true)).isFalse();
        assertThat(result.cancel(true)).isFalse();
        assertThat(cancellations).hasValue(0);
    }

    private static void assertCancellationBeforeCallback(SpringAiModel model, Runnable assertion) throws Exception {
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
        }, "spring-ai-test-cancel");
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

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "test")), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30), () -> false);
    }
}
