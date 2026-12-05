package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class OwnerCleanupFailureTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ownerClosesEverySessionAndRetainsItsFailure(boolean fatal) {
        var clock = new CleanupClock();
        var owner = HarnessAgent.of(definition(new CompletableFuture<>(), new CountDownLatch(0), new AtomicReference<>()),
                AgentHarness.builder().clock(clock).build(), AgentRunnerOptions.builder().clock(clock).build());
        var first = owner.openSession();
        var second = owner.openSession();
        Throwable failure = failure(fatal);
        try {
            clock.failNext(failure, () -> {});
            assertSame(failure, assertThrows(Throwable.class, owner::close));
            assertTrue(first.snapshot().closed());
            assertTrue(second.snapshot().closed(), "the first Session failure must not abandon another owned Session");
            assertThrows(SessionCommandRejectedException.class, () -> second.submit("after close", "new-key"));
            assertSame(failure, assertThrows(Throwable.class, owner::close));
            assertSame(failure, assertThrows(Throwable.class, first::close));
            assertDoesNotThrow(second::close);
        } finally {
            clock.disarm();
            quietly(owner);
            quietly(first);
            quietly(second);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sessionStillRevokesItsOriginalRunAndSettlesQueuedObservers(boolean fatal) throws Exception {
        var clock = new CleanupClock();
        var response = new CompletableFuture<ModelResponse>();
        var entered = new CountDownLatch(1);
        var context = new AtomicReference<ModelCallContext>();
        ExecutorService borrowed = Executors.newSingleThreadExecutor();
        var session = new AgentSession(definition(response, entered, context), AgentHarness.builder().clock(clock).build(),
                AgentRunnerOptions.builder().clock(clock).executor(borrowed).build(), 2);
        Throwable failure = failure(fatal);
        try {
            var running = session.submit("running", "running-key");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var queued = session.submit("queued", "queued-key");
            clock.failNext(failure, () -> {});
            assertSame(failure, assertThrows(Throwable.class, session::close));
            assertTrue(context.get().cancellationToken().isCancellationRequested(), "cleanup must revoke the original Run");
            session.completion(running.targetTurn().orElseThrow().turnId()).handle((value, problem) -> null)
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            var queuedResult = session.completion(queued.targetTurn().orElseThrow().turnId()).handle((value, problem) -> {
                if (problem != null) assertSame(failure, unwrap(problem));
                else assertEquals(TurnStatus.CANCELLED, value.status());
                return null;
            }).toCompletableFuture();
            queuedResult.get(5, TimeUnit.SECONDS);
            assertSame(queued, session.receipt("queued-key").orElseThrow());
            assertFalse(borrowed.isShutdown());
            assertEquals("borrowed", borrowed.submit(() -> "borrowed").get(5, TimeUnit.SECONDS));
            assertSame(failure, assertThrows(Throwable.class, session::close));
        } finally {
            clock.disarm();
            response.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("cleanup"), "done", List.of())));
            quietly(session);
            borrowed.shutdownNow();
        }
    }

    @Test
    void concurrentCloseReportsInProgressThenRetainsTheOriginalCleanupResult() throws Exception {
        var clock = new CleanupClock();
        var owner = HarnessAgent.of(definition(new CompletableFuture<>(), new CountDownLatch(0), new AtomicReference<>()),
                AgentHarness.builder().clock(clock).build(), AgentRunnerOptions.builder().clock(clock).build());
        owner.openSession();
        owner.openSession();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var secondEntered = new CountDownLatch(1);
        var failure = new IllegalStateException("original cleanup");
        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            var first = callers.submit(() -> {
                clock.failNext(failure, () -> {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("cleanup not released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                });
                return capture(owner::close);
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var second = callers.submit(() -> {
                secondEntered.countDown();
                return capture(owner::close);
            });
            assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
            assertEquals("Harness owner cleanup is in progress",
                    assertInstanceOf(IllegalStateException.class, second.get(2, TimeUnit.SECONDS)).getMessage());
            release.countDown();
            assertSame(failure, first.get(5, TimeUnit.SECONDS));
            assertSame(failure, capture(owner::close));
        } finally {
            release.countDown();
            clock.disarm();
            quietly(owner);
            callers.shutdownNow();
        }
    }

    @Test
    void reentrantCloseDoesNotWaitForItself() throws Exception {
        var clock = new CleanupClock();
        var owner = HarnessAgent.of(definition(new CompletableFuture<>(), new CountDownLatch(0), new AtomicReference<>()),
                AgentHarness.builder().clock(clock).build(), AgentRunnerOptions.builder().clock(clock).build());
        var session = owner.openSession();
        var failure = new AssertionError("reentrant cleanup");
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            var result = caller.submit(() -> {
                clock.failNext(failure, () -> {
                    owner.close();
                    session.close();
                });
                return capture(owner::close);
            });
            assertSame(failure, result.get(5, TimeUnit.SECONDS));
            assertSame(failure, capture(owner::close));
        } finally {
            clock.disarm();
            quietly(owner);
            caller.shutdownNow();
        }
    }

    @Test
    void repeatedExceptionInstanceDoesNotInterruptCleanupAggregation() {
        var clock = new CleanupClock();
        var owner = HarnessAgent.of(definition(new CompletableFuture<>(), new CountDownLatch(0), new AtomicReference<>()),
                AgentHarness.builder().clock(clock).build(), AgentRunnerOptions.builder().clock(clock).build());
        owner.openSession();
        var second = owner.openSession();
        var failure = new AssertionError("same retained failure");
        try {
            clock.failNext(failure, () -> clock.failNext(failure, () -> {}));
            assertSame(failure, capture(owner::close));
            assertTrue(second.snapshot().closed());
            assertSame(failure, capture(owner::close));
            assertEquals(0, failure.getSuppressed().length);
        } finally {
            clock.disarm();
            quietly(owner);
            quietly(second);
        }
    }

    @Test
    void laterFatalFailureRetainsTheOriginalOrdinaryFailure() {
        var clock = new CleanupClock();
        var owner = HarnessAgent.of(definition(new CompletableFuture<>(), new CountDownLatch(0), new AtomicReference<>()),
                AgentHarness.builder().clock(clock).build(), AgentRunnerOptions.builder().clock(clock).build());
        owner.openSession();
        var second = owner.openSession();
        var ordinary = new IllegalStateException("original ordinary failure");
        var fatal = new AssertionError("later fatal failure");
        try {
            clock.failNext(ordinary, () -> clock.failNext(fatal, () -> {}));
            assertSame(fatal, capture(owner::close));
            assertArrayEquals(new Throwable[] { ordinary }, fatal.getSuppressed());
            assertTrue(second.snapshot().closed());
            assertSame(fatal, capture(owner::close));
        } finally {
            clock.disarm();
            quietly(owner);
            quietly(second);
        }
    }

    @Test
    void crossOwnerReentryCannotWaitOnItsOwnSessionCleanup() throws Exception {
        var clock = new CleanupClock();
        var owner = HarnessAgent.of(definition(new CompletableFuture<>(), new CountDownLatch(0), new AtomicReference<>()),
                AgentHarness.builder().clock(clock).build(), AgentRunnerOptions.builder().clock(clock).build());
        var session = owner.openSession();
        var second = owner.openSession();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var failure = new AssertionError("original Session cleanup");
        var reentry = new AtomicReference<Throwable>();
        ExecutorService callers = Executors.newFixedThreadPool(2, task -> {
            Thread thread = new Thread(task, "owner-cleanup-reentry-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            var child = callers.submit(() -> {
                clock.failNext(failure, () -> {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("owner close not entered");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    reentry.set(capture(owner::close));
                });
                return capture(session::close);
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var parent = callers.submit(() -> capture(owner::close));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (owner.remainingSessionCapacity() != 0 && System.nanoTime() < until) Thread.sleep(1);
            assertEquals(0, owner.remainingSessionCapacity(), "parent must close admission before reentry");
            release.countDown();
            assertSame(failure, child.get(5, TimeUnit.SECONDS));
            Throwable parentFailure = parent.get(5, TimeUnit.SECONDS);
            // The parent may observe either the still-running cleanup or its retained failure.
            if (parentFailure != failure) assertEquals("Session cleanup is in progress",
                    assertInstanceOf(IllegalStateException.class, parentFailure).getMessage());
            assertTrue(second.snapshot().closed(), "an unresolved child must not abandon the next child");
            assertEquals("Harness owner cleanup is in progress",
                    assertInstanceOf(IllegalStateException.class, reentry.get()).getMessage());
            assertSame(parentFailure, capture(owner::close));
            assertSame(failure, capture(session::close));
        } finally {
            release.countDown();
            clock.disarm();
            // A failed deadlock regression must not hang the validation JVM.
            callers.shutdownNow();
        }
    }

    private static Agent definition(CompletableFuture<ModelResponse> response, CountDownLatch entered,
            AtomicReference<ModelCallContext> observed) {
        var model = new AgentModel() {
            public String id() { return "cleanup-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                observed.set(context);
                entered.countDown();
                return response;
            }
        };
        return Agent.builder().id("cleanup-agent").instructions("Answer").model(model).build();
    }

    private static Throwable failure(boolean fatal) {
        return fatal ? new AssertionError("cleanup clock failed") : new IllegalStateException("cleanup clock failed");
    }

    private static Throwable capture(Runnable action) {
        try { action.run(); return null; }
        catch (RuntimeException | Error failure) { return failure; }
    }

    private static void quietly(AutoCloseable value) {
        try { value.close(); } catch (Exception | Error ignored) { }
    }

    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure;
    }

    private static final class CleanupClock extends Clock {
        private record Armed(Thread thread, Throwable failure, Runnable callback) {}
        private final AtomicReference<Armed> armed = new AtomicReference<>();
        void failNext(Throwable failure, Runnable callback) {
            armed.set(new Armed(Thread.currentThread(), failure, callback));
        }
        void disarm() { armed.set(null); }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() {
            Armed value = armed.get();
            if (value != null && value.thread() == Thread.currentThread() && armed.compareAndSet(value, null)) {
                value.callback().run();
                if (value.failure() instanceof Error error) throw error;
                throw (RuntimeException) value.failure();
            }
            return Instant.parse("2026-11-18T00:00:00Z");
        }
    }
}
