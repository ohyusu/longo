package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(12)
class SpringAiStreamingDispatchTest {
    @Test
    void blockedPublisherPreparationCannotPreventObtainingTheCancellationHandle() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var retired = new CountDownLatch(1);
        var subscriptions = new AtomicInteger();
        var workers = Executors.newSingleThreadExecutor();
        var caller = Executors.newSingleThreadExecutor();
        try {
            var model = SpringAiModel.builder(provider(prompt -> {
                entered.countDown();
                awaitIgnoringInterruption(release);
                retired.countDown();
                return Flux.defer(() -> {
                    subscriptions.incrementAndGet();
                    return Flux.never();
                });
            })).executor(workers).build();
            var launch = caller.submit(() -> model.generate(request(), context(new AtomicBoolean()), ignored -> {})
                    .toCompletableFuture());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<ModelResponse> result = launch.get(1, TimeUnit.SECONDS);
            assertThat(result.cancel(true)).isTrue();
            release.countDown();
            assertThat(retired.await(3, TimeUnit.SECONDS)).isTrue();
            workers.shutdown();
            assertThat(workers.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
            assertThat(subscriptions).as("cancelled preparation must not enter the publisher afterwards").hasValue(0);
        } finally {
            release.countDown();
            caller.shutdownNow();
            workers.shutdownNow();
            assertThat(caller.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
            assertThat(workers.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void cancelReachesSubscriptionEvenWhenSynchronousPublisherHasNotReturnedFromSubscribe() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var caller = Executors.newSingleThreadExecutor();
        var workers = Executors.newSingleThreadExecutor();
        try {
            var model = SpringAiModel.builder(provider(prompt -> Flux.<ChatResponse>create(sink -> {
                entered.countDown();
                awaitIgnoringInterruption(release);
            }).doOnCancel(cancelled::countDown))).executor(workers).build();
            var launch = caller.submit(() -> model.generate(request(), context(new AtomicBoolean()), ignored -> {})
                    .toCompletableFuture());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<ModelResponse> result = launch.get(1, TimeUnit.SECONDS);
            assertThat(result.cancel(true)).isTrue();
            assertThat(cancelled.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(release.getCount()).isOne();
            assertThat(result).isCancelled();
        } finally {
            release.countDown();
            caller.shutdownNow();
            workers.shutdownNow();
            assertThat(caller.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
            assertThat(workers.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void queuedStreamingPreparationRechecksCancellationBeforeCallingProvider() {
        var queued = new AtomicReference<Runnable>();
        var cancelled = new AtomicBoolean();
        var calls = new AtomicInteger();
        var model = SpringAiModel.builder(provider(prompt -> {
            calls.incrementAndGet();
            return Flux.never();
        })).executor(queued::set).build();
        var result = model.generate(request(), context(cancelled), ignored -> {}).toCompletableFuture();
        assertThat(queued.get()).isNotNull();
        cancelled.set(true);
        queued.get().run();
        assertThatThrownBy(result::join).hasCauseInstanceOf(AgentCancellationException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void cancellationDuringProviderPreparationCannotStartALaterSubscription() throws Exception {
        var cancelled = new AtomicBoolean();
        var subscriptions = new AtomicInteger();
        var model = SpringAiModel.builder(provider(prompt -> {
            cancelled.set(true);
            return Flux.defer(() -> {
                subscriptions.incrementAndGet();
                return Flux.never();
            });
        })).build();
        var result = model.generate(request(), context(cancelled), ignored -> {}).toCompletableFuture();
        try {
            assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ModelExecutionException.class)
                    .satisfies(failure -> {
                        var cause = (ModelExecutionException) failure.getCause();
                        assertThat(cause.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
                        assertThat(cause.getCause()).isInstanceOf(AgentCancellationException.class);
                    });
            assertThat(subscriptions).hasValue(0);
        } finally {
            result.cancel(true);
        }
    }

    @Test
    void rejectedStreamingLaunchIsKnownNotToHaveEnteredProvider() {
        var calls = new AtomicInteger();
        var model = SpringAiModel.builder(provider(prompt -> {
            calls.incrementAndGet();
            return Flux.never();
        })).executor(ignored -> { throw new RejectedExecutionException("test"); }).build();
        var result = model.generate(request(), context(new AtomicBoolean()), ignored -> {}).toCompletableFuture();
        assertThat(result).isCompletedExceptionally();
        assertThatThrownBy(result::join).hasCauseInstanceOf(ModelExecutionException.class)
                .satisfies(failure -> {
                    var cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                    assertThat(cause.errorCode()).isEqualTo("SPRING_AI_DISPATCH_REJECTED");
                });
        assertThat(calls).hasValue(0);
    }

    private static ChatModel provider(Function<Prompt, Flux<ChatResponse>> stream) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new AssertionError("Unexpected blocking call");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return stream.apply(prompt);
            }
        };
    }

    private static void awaitIgnoringInterruption(CountDownLatch release) {
        boolean interrupted = false;
        while (release.getCount() > 0) {
            try {
                release.await();
            } catch (InterruptedException interruption) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "work")), List.of(), Map.of());
    }

    private static ModelCallContext context(AtomicBoolean cancelled) {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60), cancelled::get);
    }
}
