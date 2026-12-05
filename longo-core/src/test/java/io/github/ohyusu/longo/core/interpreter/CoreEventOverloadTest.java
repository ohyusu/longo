package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CoreEventOverloadTest {
    @Test
    void saturatedObserversReceiveExplicitFailureWithoutBlockingRunCompletionOrOwnerClose() throws Exception {
        var response = new CompletableFuture<ModelResponse>();
        var entered = new CountDownLatch(16);
        var release = new CountDownLatch(1);
        var errorEntered = new CountDownLatch(1);
        var errorRelease = new CountDownLatch(1);
        var caller = Executors.newSingleThreadExecutor();
        var overflow = new Probe(errorEntered, errorRelease);
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().maxConcurrentRuns(1).build())) {
            var handle = runner.start(agent(response), AgentRequest.text("one original run"));
            for (int i = 0; i < 16; i++) handle.events().subscribe(new BlockingObserver(entered, release));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // Admission and request must return even though all delivery callbacks are blocked.
            caller.submit(() -> handle.events().subscribe(overflow)).get(2, TimeUnit.SECONDS);
            response.complete(answer());
            assertThat(handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS).termination())
                    .isEqualTo(RunTermination.COMPLETED);
            caller.submit(runner::close).get(2, TimeUnit.SECONDS);
            assertThat(errorEntered.getCount()).isEqualTo(1);

            release.countDown();
            assertThat(errorEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(overflow.failure.get()).isInstanceOf(RejectedExecutionException.class);
            assertThat(overflow.callbackThread.get()).startsWith("longo-events-");
            assertThat(overflow.next).hasValue(0);
            assertThat(overflow.errors).hasValue(1);
            assertThat(overflow.completed).hasValue(0);
            assertThat(handle.result().toCompletableFuture().isDone()).isTrue();
            errorRelease.countDown();
            assertThat(overflow.finished.await(5, TimeUnit.SECONDS)).isTrue();

            // Full terminal history remains available to a fresh observer after owner close.
            var replay = new Probe(new CountDownLatch(0), new CountDownLatch(0));
            handle.events().subscribe(replay);
            assertThat(replay.finished.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(replay.next.get()).isPositive();
            assertThat(replay.completed).hasValue(1);
            assertThat(replay.errors).hasValue(0);
        } finally {
            release.countDown();
            errorRelease.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void cancelledQueuedOverloadDoesNotSignalOrRetainItsReservationAfterDrain() throws Exception {
        var delivery = new EventDeliveryExecutor(1);
        var publisher = new ReplayEventPublisher<AgentEvent>(delivery);
        var entered = new CountDownLatch(16);
        var release = new CountDownLatch(1);
        try {
            // Fill all 64 Runner-wide reservations without blocking a worker yet.
            var leases = new java.util.ArrayList<EventDeliveryExecutor.Lease>();
            for (int i = 0; i < 64; i++) leases.add(delivery.reserve());
            assertThat(leases).doesNotContainNull();
            assertThat(delivery.reserve()).isNull();
            leases.forEach(EventDeliveryExecutor.Lease::close);
            var replacement = delivery.reserve();
            assertThat(replacement).isNotNull();
            replacement.close();

            var event = event();
            publisher.submit(event);
            for (int i = 0; i < 16; i++) publisher.subscribe(new BlockingObserver(entered, release));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var cancelled = new Probe(new CountDownLatch(0), new CountDownLatch(0));
            publisher.subscribe(cancelled);
            cancelled.subscription.get().cancel();
            publisher.complete();
            release.countDown();
            // A sentinel queues behind the cancelled notification; its start proves drain.
            var sentinel = delivery.reserve();
            var drained = new CountDownLatch(1);
            assertThat(sentinel.execute(drained::countDown, drained::countDown)).isTrue();
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
            sentinel.close();
            assertThat(cancelled.errors).hasValue(0);
            assertThat(cancelled.completed).hasValue(0);
            assertThat(cancelled.next).hasValue(0);
        } finally {
            release.countDown();
            delivery.shutdown();
        }
    }

    private static AgentEvent event() {
        return new AgentEvent("first", io.github.ohyusu.longo.api.identity.RunId.of("capacity-test"),
                1, java.time.Instant.now(), io.github.ohyusu.longo.api.event.AgentEventCodes.RUN_STARTED,
                java.util.Optional.empty(), java.util.Optional.empty(), java.util.Map.of());
    }

    private static Agent agent(CompletableFuture<ModelResponse> response) {
        return Agent.builder().id("event-overload").instructions("Answer").model(new AgentModel() {
            @Override public String id() { return "controlled"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) { return response; }
        }).build();
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "done", List.of()));
    }

    private static final class BlockingObserver implements Flow.Subscriber<AgentEvent> {
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private Flow.Subscription subscription;
        BlockingObserver(CountDownLatch entered, CountDownLatch release) { this.entered = entered; this.release = release; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }
        @Override public void onNext(AgentEvent event) {
            entered.countDown();
            await(release);
            subscription.cancel();
        }
        @Override public void onError(Throwable failure) { throw new AssertionError(failure); }
        @Override public void onComplete() { }
    }

    private static final class Probe implements Flow.Subscriber<AgentEvent> {
        final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicReference<String> callbackThread = new AtomicReference<>();
        final AtomicInteger next = new AtomicInteger(), errors = new AtomicInteger(), completed = new AtomicInteger();
        final CountDownLatch finished = new CountDownLatch(1);
        private final CountDownLatch entered, release;
        Probe(CountDownLatch entered, CountDownLatch release) { this.entered = entered; this.release = release; }
        @Override public void onSubscribe(Flow.Subscription value) { subscription.set(value); value.request(Long.MAX_VALUE); }
        @Override public void onNext(AgentEvent event) { next.incrementAndGet(); }
        @Override public void onError(Throwable error) {
            failure.set(error);
            callbackThread.set(Thread.currentThread().getName());
            errors.incrementAndGet();
            entered.countDown();
            await(release);
            finished.countDown();
        }
        @Override public void onComplete() { completed.incrementAndGet(); finished.countDown(); }
    }

    private static void await(CountDownLatch latch) {
        try { if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("Callback was not released"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
}
