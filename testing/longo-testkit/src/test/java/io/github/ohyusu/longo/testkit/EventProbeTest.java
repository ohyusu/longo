package io.github.ohyusu.longo.testkit;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;

class EventProbeTest {
    @Test
    void awaitRestoresInterruptStatus() throws Exception {
        EventProbe probe = new EventProbe();
        CountDownLatch awaiting = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<AssertionError> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            awaiting.countDown();
            try {
                probe.await(Duration.ofSeconds(10));
            } catch (AssertionError expected) {
                interrupted.set(Thread.currentThread().isInterrupted());
                failure.set(expected);
            }
        }, "event-probe-interrupt-test");

        waiter.start();
        assertThat(awaiting.await(1, TimeUnit.SECONDS)).isTrue();
        waiter.interrupt();
        waiter.join(2_000L);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isNotNull().hasCauseInstanceOf(InterruptedException.class);
        assertThat(interrupted.get()).isTrue();
    }
}
