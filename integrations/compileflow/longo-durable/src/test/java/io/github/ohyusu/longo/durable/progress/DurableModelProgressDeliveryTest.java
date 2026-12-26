package io.github.ohyusu.longo.durable.progress;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DurableModelProgressDeliveryTest {
    private static final ModelCallContext CONTEXT = new ModelCallContext(RunId.of("original-run"),
            TurnId.of("original-turn"), Instant.now().plusSeconds(60), () -> false);
    private static final DurableEffectContext EFFECT = new DurableEffectContext("original-effect", CONTEXT.deadline());

    @Test void retriesFenceDelayedCallbacksAndCannotReopenTheClosedDispatch() throws Exception {
        var ended = new CountDownLatch(2);
        var batches = new CopyOnWriteArrayList<DurableModelProgress>();
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            batches.add(batch);
            if (batch.observationClosed()) ended.countDown();
        })) {
            var stream = delivery.open(CONTEXT, EFFECT);
            var original = stream.forAttempt(1);
            original.accept(new ModelStreamEvent.OutputTextDelta("first"));
            var retry = stream.forAttempt(2);
            original.accept(new ModelStreamEvent.OutputTextDelta("late"));
            stream.forAttempt(1).accept(new ModelStreamEvent.OutputTextDelta("obsolete"));
            retry.accept(new ModelStreamEvent.OutputTextDelta("second"));
            stream.close();
            retry.accept(new ModelStreamEvent.OutputTextDelta("after close"));
            stream.forAttempt(3).accept(new ModelStreamEvent.OutputTextDelta("after close"));
            assertTrue(ended.await(3, TimeUnit.SECONDS));
            var closed = batches.stream().filter(DurableModelProgress::observationClosed).toList();
            assertEquals(2, closed.size());
            assertNotEquals(closed.get(0).streamId(), closed.get(1).streamId());
            assertTrue(closed.stream().allMatch(batch -> batch.throughSequence() == 1));
            assertEquals(List.of(new ModelStreamEvent.OutputTextDelta("first"), new ModelStreamEvent.OutputTextDelta("second")),
                    batches.stream().flatMap(batch -> batch.events().stream()).toList());
        }
    }

    @Test void slowConsumerCoalescesWithoutBlockingAndPreservesOriginalIdentityAndAttemptBoundary() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var batches = new CopyOnWriteArrayList<DurableModelProgress>();
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            batches.add(batch);
            if (batches.size() == 1) { entered.countDown(); await(release); }
            if (batch.observationClosed()) ended.countDown();
        })) {
            try (var stream = delivery.open(CONTEXT, EFFECT)) {
                stream.accept(new ModelStreamEvent.OutputTextDelta("first"));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                    for (int i = 0; i < 2_000; i++) stream.accept(new ModelStreamEvent.OutputTextDelta("x"));
                    stream.accept(new ModelStreamEvent.ProviderEvent("model.attempt-reserved",
                            Map.of("attempt", "2", "binding", "original-request-binding")));
                    stream.accept(new ModelStreamEvent.OutputTextDelta("next-attempt"));
                });
            }
            release.countDown();
            assertTrue(ended.await(2, TimeUnit.SECONDS));
            assertEquals(2, batches.size());
            var tail = batches.get(1);
            assertEquals(CONTEXT.runId(), tail.runId());
            assertEquals(CONTEXT.turnId(), tail.turnId());
            assertEquals(EFFECT.effectId(), tail.effectId());
            assertEquals(batches.get(0).streamId(), tail.streamId());
            assertEquals(2_003, tail.throughSequence());
            assertFalse(tail.truncated());
            assertEquals(List.of(new ModelStreamEvent.OutputTextDelta("x".repeat(2_000)),
                    new ModelStreamEvent.ProviderEvent("model.attempt-reserved",
                            Map.of("attempt", "2", "binding", "original-request-binding")),
                    new ModelStreamEvent.OutputTextDelta("next-attempt")), tail.events());
        } finally { release.countDown(); }
    }

    @Test void eventAndCharacterBoundsCloseOnlyTheProjectionWithAnExplicitGap() throws Exception {
        for (boolean largeText : List.of(true, false)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var ended = new CountDownLatch(1);
            var batches = new CopyOnWriteArrayList<DurableModelProgress>();
            try (var delivery = new DurableModelProgressDelivery(batch -> {
                batches.add(batch);
                if (batches.size() == 1) { entered.countDown(); await(release); }
                if (batch.observationClosed()) ended.countDown();
            })) {
                var stream = delivery.open(CONTEXT, EFFECT);
                stream.accept(new ModelStreamEvent.OutputTextDelta("start"));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int i = 0; i < 1_000; i++) {
                    stream.accept(largeText ? new ModelStreamEvent.OutputTextDelta("x".repeat(8_192))
                            : new ModelStreamEvent.ProviderEvent("provider.fragment", Map.of("index", Integer.toString(i))));
                }
                stream.close();
                release.countDown();
                assertTrue(ended.await(2, TimeUnit.SECONDS));
                assertEquals(2, batches.size());
                var terminal = batches.get(1);
                assertTrue(terminal.truncated());
                assertTrue(terminal.observationClosed());
                assertEquals(largeText ? 8 : 64, terminal.events().size());
                assertTrue(terminal.events().stream().mapToInt(DurableModelProgress::characters).sum() <= 65_536);
                assertEquals(largeText ? 10 : 66, terminal.throughSequence());
            } finally { release.countDown(); }
        }
    }

    @Test void observerFailureIsIsolatedAndLaterStreamsStillDeliver() throws Exception {
        var failed = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            thread.set(Thread.currentThread());
            if (batch.effectId().equals("original-effect")) {
                failed.countDown();
                throw new IllegalStateException("display unavailable");
            }
            delivered.countDown();
        })) {
            try (var stream = delivery.open(CONTEXT, EFFECT)) {
                stream.accept(new ModelStreamEvent.OutputTextDelta("first"));
            }
            assertTrue(failed.await(2, TimeUnit.SECONDS));
            try (var stream = delivery.open(CONTEXT, new DurableEffectContext("second-effect", EFFECT.deadline()))) {
                stream.accept(new ModelStreamEvent.OutputTextDelta("second"));
            }
            assertTrue(delivered.await(2, TimeUnit.SECONDS));
            assertTrue(delivery.observerFailures() >= 1);
            assertNotSame(Thread.currentThread(), thread.get());
        }
        thread.get().join(2_000);
        assertFalse(thread.get().isAlive());
    }

    @Test void streamAdmissionIsBoundedAndCloseInterruptsTheSingleWorker() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        var delivery = new DurableModelProgressDelivery(batch -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            try { new CountDownLatch(1).await(); }
            catch (InterruptedException expected) { interrupted.countDown(); Thread.currentThread().interrupt(); }
        });
        var streams = new ArrayList<DurableModelProgressDelivery.Stream>();
        try {
            for (int i = 0; i < 64; i++) streams.add(delivery.open(CONTEXT, EFFECT));
            streams.get(0).accept(new ModelStreamEvent.OutputTextDelta("blocked display"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 100; i++) {
                try (var refused = delivery.open(CONTEXT, EFFECT)) {
                    refused.accept(new ModelStreamEvent.OutputTextDelta("not retained"));
                }
            }
            assertEquals(100, delivery.rejectedStreams());
            delivery.close();
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
            worker.get().join(2_000);
            assertFalse(worker.get().isAlive());
            try (var refused = delivery.open(CONTEXT, EFFECT)) {
                refused.accept(new ModelStreamEvent.OutputTextDelta("closed"));
            }
            assertEquals(101, delivery.rejectedStreams());
        } finally {
            delivery.close();
            streams.forEach(DurableModelProgressDelivery.Stream::close);
        }
    }

    @Test void lateEventsCannotReopenAClosedObservationAndDispatchIdsDoNotBecomeBusinessIds() throws Exception {
        var ended = new CountDownLatch(2);
        var batches = new CopyOnWriteArrayList<DurableModelProgress>();
        try (var delivery = new DurableModelProgressDelivery(batch -> {
            batches.add(batch);
            if (batch.observationClosed()) ended.countDown();
        })) {
            var first = delivery.open(CONTEXT, EFFECT);
            first.close();
            first.accept(new ModelStreamEvent.OutputTextDelta("late"));
            var second = delivery.open(CONTEXT, EFFECT);
            second.close();
            assertTrue(ended.await(2, TimeUnit.SECONDS));
            assertEquals(2, batches.size());
            assertTrue(batches.stream().allMatch(batch -> batch.events().isEmpty() && batch.throughSequence() == 0));
            assertNotEquals(batches.get(0).streamId(), batches.get(1).streamId());
            assertEquals(batches.get(0).effectId(), batches.get(1).effectId());
        }
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
