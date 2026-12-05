package io.github.ohyusu.longo.service;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.session.ModelProgressResponse.Preview;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/** Real bounded delivery exercises the managed preview owner; no authority or database is called per frame. */
class ManagedModelProgressTest {
    @Test void exposesOnlyCumulativeTextAndClosingObservationDoesNotCreateAResult() throws Exception {
        try (var owner = new ManagedModelProgress()) {
            var stream = open(owner, "run");
            stream.accept(new ModelStreamEvent.OutputTextDelta("你好 "));
            stream.accept(new ModelStreamEvent.ProviderEvent("provider.private", Map.of("credential", "not-public")));
            stream.accept(new ModelStreamEvent.OutputTextDelta("world"));
            var active = await(owner, "run", p -> p.throughSequence() == 3);
            assertEquals("你好 world", active.text());
            assertFalse(active.observationClosed());
            assertFalse(active.toString().contains("world"));
            stream.close();
            var closed = await(owner, "run", Preview::observationClosed);
            assertEquals(active.observationId(), closed.observationId());
            assertEquals(active.text(), closed.text());
            assertEquals(3, closed.throughSequence());
            stream.accept(new ModelStreamEvent.OutputTextDelta("late"));
            assertEquals(closed, owner.snapshot("run").orElseThrow());
            try (var next = open(owner, "run")) {
                next.accept(new ModelStreamEvent.OutputTextDelta("next dispatch"));
                var replaced = await(owner, "run", p -> !p.observationId().equals(closed.observationId()));
                assertEquals("next dispatch", replaced.text());
                assertFalse(replaced.observationClosed());
            }
        }
    }

    @Test void cumulativeTextBoundPreservesUnicodeAndContinuesObservationMetadata() throws Exception {
        try (var owner = new ManagedModelProgress(); var stream = open(owner, "bounded")) {
            for (int i = 1; i <= 7; i++) {
                stream.accept(new ModelStreamEvent.OutputTextDelta("x".repeat(8192)));
                int sequence = i;
                await(owner, "bounded", p -> p.throughSequence() == sequence);
            }
            stream.accept(new ModelStreamEvent.OutputTextDelta("x".repeat(8191)));
            await(owner, "bounded", p -> p.throughSequence() == 8);
            stream.accept(new ModelStreamEvent.OutputTextDelta("🌍"));
            var bounded = await(owner, "bounded", Preview::truncated);
            assertEquals(65535, bounded.text().length());
            assertFalse(Character.isHighSurrogate(bounded.text().charAt(bounded.text().length() - 1)));
            stream.accept(new ModelStreamEvent.OutputTextDelta("ignored"));
            stream.close();
            var closed = await(owner, "bounded", Preview::observationClosed);
            assertEquals(bounded.text(), closed.text());
            assertEquals(10, closed.throughSequence());
            assertTrue(closed.truncated());
        }
    }

    @Test void saturationCannotEvictActivePreviewsAndClosedEntriesLeaveFirst() throws Exception {
        var streams = new ArrayList<DurableModelProgressDelivery.Stream>();
        try (var owner = new ManagedModelProgress()) {
            for (int i = 0; i < ManagedModelProgress.MAX_RUNS; i++) {
                var stream = open(owner, "run-" + i);
                streams.add(stream);
                stream.accept(new ModelStreamEvent.OutputTextDelta("prefix-" + i));
                await(owner, "run-" + i, p -> p.throughSequence() == 1);
            }
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                try (var refused = open(owner, "refused")) {
                    for (int i = 0; i < 1000; i++) refused.accept(new ModelStreamEvent.OutputTextDelta("ignored"));
                }
            });
            assertEquals(1, owner.delivery().rejectedStreams());
            assertTrue(owner.snapshot("refused").isEmpty());
            for (int i = 0; i < 64; i++) assertEquals("prefix-" + i, owner.snapshot("run-" + i).orElseThrow().text());
            streams.get(0).close();
            await(owner, "run-0", Preview::observationClosed);
            try (var incoming = open(owner, "incoming")) {
                incoming.accept(new ModelStreamEvent.OutputTextDelta("admitted preview"));
                await(owner, "incoming", p -> p.throughSequence() == 1);
                assertTrue(owner.snapshot("run-0").isEmpty());
                for (int i = 1; i < 64; i++) assertTrue(owner.snapshot("run-" + i).isPresent());
            }
        } finally { streams.forEach(DurableModelProgressDelivery.Stream::close); }
    }

    @Test void onlyClosedEntriesExpireAndServiceCloseDiscardsAllObservationState() throws Exception {
        var time = new AtomicLong(10);
        var owner = new ManagedModelProgress(time::get);
        try (var active = open(owner, "active"); var closed = open(owner, "closed")) {
            active.accept(new ModelStreamEvent.OutputTextDelta("active"));
            closed.accept(new ModelStreamEvent.OutputTextDelta("closed"));
            closed.close();
            await(owner, "closed", Preview::observationClosed);
            time.addAndGet(ManagedModelProgress.CLOSED_RETENTION_NANOS - 1);
            assertTrue(owner.snapshot("closed").isPresent());
            time.incrementAndGet();
            assertTrue(owner.snapshot("closed").isEmpty(), "Reads must not extend retention");
            assertTrue(owner.snapshot("active").isPresent(), "An active observation is not time-evicted");
            owner.close();
            assertTrue(owner.snapshot("active").isEmpty());
            active.accept(new ModelStreamEvent.OutputTextDelta("late"));
            assertTrue(owner.snapshot("active").isEmpty());
        } finally { owner.close(); }
    }

    @Test void deliveryOverflowKeepsTheRetainedPrefixAndNeverWaitsForAReader() throws Exception {
        try (var owner = new ManagedModelProgress(); var stream = open(owner, "overflow")) {
            stream.accept(new ModelStreamEvent.OutputTextDelta("original-prefix"));
            await(owner, "overflow", p -> p.throughSequence() == 1);
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                for (int i = 0; i < 4096; i++) stream.accept(new ModelStreamEvent.OutputTextDelta("x".repeat(8192)));
            });
            stream.close();
            var result = await(owner, "overflow", Preview::observationClosed);
            assertTrue(result.text().startsWith("original-prefix"));
            assertTrue(result.text().length() <= Preview.MAX_CHARACTERS);
            assertTrue(result.truncated());
            assertEquals(0, owner.delivery().observerFailures());
        }
    }

    private static DurableModelProgressDelivery.Stream open(ManagedModelProgress owner, String run) {
        Instant deadline = Instant.now().plusSeconds(30);
        return owner.delivery().open(new ModelCallContext(RunId.of(run), TurnId.of("turn"), deadline, () -> false),
                new DurableEffectContext("effect", deadline));
    }

    private static Preview await(ManagedModelProgress owner, String run, Predicate<Preview> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            var snapshot = owner.snapshot(run);
            if (snapshot.isPresent() && condition.test(snapshot.orElseThrow())) return snapshot.orElseThrow();
            Thread.sleep(2);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Expected preview boundary did not arrive: " + run);
    }
}
