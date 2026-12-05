package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.durable.admission.DurableAgentInbox;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DurableAgentHostLifecycleTest {
    @Test
    void restartRejectsDeadlineWorkerThatIsStillStopping() throws Exception {
        Gate gate = new Gate();
        DurableAgentHost host = host(gate::expire);
        try {
            host.start();
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
            interruptStop(host);

            IllegalStateException failure = assertThrows(IllegalStateException.class, host::start);
            assertTrue(failure.getMessage().contains("stopping"));
            assertEquals(1, gate.calls.get());
        } finally {
            gate.release.countDown();
            Thread.interrupted();
            host.close();
        }
    }

    @Test
    void restartResumesDeadlineDeliveryAfterInterruptedStopCompletes() throws Exception {
        Gate gate = new Gate();
        DurableAgentHost host = host(gate::expire);
        try {
            host.start();
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
            interruptStop(host);
            gate.release.countDown();
            gate.firstWorker.get().join(5_000);
            assertFalse(gate.firstWorker.get().isAlive());

            host.start();

            assertTrue(gate.restarted.await(5, TimeUnit.SECONDS),
                    "A completed interrupted stop must not permanently disable deadline delivery");
            assertNotSame(gate.firstWorker.get(), gate.nextWorker.get());
        } finally {
            gate.release.countDown();
            Thread.interrupted();
            host.close();
        }
    }

    @Test
    void ordinaryStopAndStartUseANewDeadlineWorker() throws Exception {
        Gate gate = new Gate();
        gate.release.countDown();
        DurableAgentHost host = host(gate::expire);
        try {
            host.start();
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
            host.stop();
            gate.firstWorker.get().join(5_000);
            assertFalse(gate.firstWorker.get().isAlive());

            host.start();

            assertTrue(gate.restarted.await(5, TimeUnit.SECONDS));
            assertNotSame(gate.firstWorker.get(), gate.nextWorker.get());
        } finally {
            host.close();
        }
    }

    private static void interruptStop(DurableAgentHost host) {
        Thread.currentThread().interrupt();
        try {
            IllegalStateException failure = assertThrows(IllegalStateException.class, host::stop);
            assertEquals("Interaction deadline shutdown interrupted", failure.getMessage());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static DurableAgentHost host(Runnable expire) {
        DurableStore store = (DurableStore) Proxy.newProxyInstance(DurableStore.class.getClassLoader(),
                new Class<?>[] {DurableStore.class}, (proxy, method, args) -> {
                    if (method.getName().startsWith("supports")) return false;
                    throw new AssertionError("Unexpected Process store operation: " + method.getName());
                });
        DurableAgentInbox inbox = (DurableAgentInbox) Proxy.newProxyInstance(DurableAgentInbox.class.getClassLoader(),
                new Class<?>[] {DurableAgentInbox.class}, (proxy, method, args) -> {
                    if (method.getName().equals("expireDue")) {
                        expire.run();
                        return null;
                    }
                    throw new AssertionError("Unexpected Inbox operation: " + method.getName());
                });
        // The real native engine is assembled, but no Process workers or database access are needed.
        return new DurableAgentHost(store, new TestEvidenceStore(), digest -> Optional.empty(), event -> {}, inbox,
                Clock.systemUTC(), builder -> builder.worker(new DurableProcessEngineConfig.Worker(
                        false, null, Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(1),
                        100, 64, 1, 1, 1)), DurableAgentPublication.NONE);
    }

    private static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch restarted = new CountDownLatch(1);
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<Thread> firstWorker = new AtomicReference<>();
        private final AtomicReference<Thread> nextWorker = new AtomicReference<>();

        private void expire() {
            if (calls.incrementAndGet() == 1) {
                firstWorker.set(Thread.currentThread());
                entered.countDown();
                boolean interrupted = false;
                for (;;) {
                    try {
                        release.await();
                        break;
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
                if (interrupted) Thread.currentThread().interrupt();
            } else if (Thread.currentThread() != firstWorker.get()) {
                nextWorker.set(Thread.currentThread());
                restarted.countDown();
            }
        }
    }
}
