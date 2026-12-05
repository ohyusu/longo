package io.github.ohyusu.longo.acp;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.session.*;
import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.test.InMemoryTransportPair;
import com.agentclientprotocol.sdk.error.AcpErrorCodes;
import com.agentclientprotocol.sdk.spec.AcpError;
import com.agentclientprotocol.sdk.spec.AcpAgentTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import reactor.core.scheduler.Schedulers;
import static org.junit.jupiter.api.Assertions.*;

/** Synchronization-gated admission and close ownership races. */
class AcpSessionCloseRaceTest {
    @Test
    void closeCapturedPromptThenRejectedSubmitNeedsNoNonexistentTurnLookup() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        ExecutorService threads = Executors.newFixedThreadPool(2);
        var submitEntered = new CountDownLatch(1); var closeCaptured = new CountDownLatch(1);
        var exchange = new CompletableFuture<CommandReply<CommandReceipt.TurnAccepted>>();
        try (var fixture = new SessionFixture(model)) {
            var created = fixture.create(); var submitKey = new AtomicReference<CommandKey>();
            var submitLookups = new AtomicInteger(); var cancels = new AtomicInteger(); var released = new AtomicInteger();
            SessionHandle handle = SessionFixture.intercept(created.handle(), (name, args) -> {
                if (name.equals("submit")) { submitKey.set((CommandKey) args[1]); submitEntered.countDown(); return exchange; }
                if (name.equals("closeNewWork")) closeCaptured.countDown();
                if (name.equals("cancelTurn")) cancels.incrementAndGet();
                if (name.equals("command") && args[0].equals(submitKey.get())) submitLookups.incrementAndGet();
                return null;
            });
            var binding = new AcpSessionBinding(created.receipt(), handle, SessionFixture.stopped(released));
            Future<AcpSessionBinding.PromptResult> prompt = threads.submit(() -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("rejected")),
                    SessionFixture.BOUND, (id, text) -> fail("Rejected SUBMIT has no output")));
            assertTrue(submitEntered.await(5, TimeUnit.SECONDS));
            Future<?> closing = threads.submit(() -> binding.close(SessionFixture.BOUND));
            assertTrue(closeCaptured.await(5, TimeUnit.SECONDS));
            assertFalse(closing.isDone(), "close has captured the original unresolved invocation");
            var error = ErrorInfo.of("SUBMISSION_REJECTED", ErrorInfo.Phase.ADMIT,
                    ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, List.of(), Optional.empty(), Optional.empty(), Optional.empty());
            exchange.complete(CommandReply.Rejected.of(CommandLookupRef.of(handle.ref().scope(), submitKey.get()), error));
            var failed = assertThrows(ExecutionException.class, () -> prompt.get(5, TimeUnit.SECONDS));
            assertInstanceOf(AcpSessionBinding.Failure.class, failed.getCause());
            assertEquals("COMMAND_NOT_ACCEPTED", ((AcpSessionBinding.Failure) failed.getCause()).code);
            closing.get(5, TimeUnit.SECONDS);
            assertEquals(0, submitLookups.get(), "confirmed non-admission is not an unresolved accepted Turn");
            assertEquals(0, cancels.get()); assertEquals(0, model.requests.size()); assertEquals(1, released.get());
            binding.close(SessionFixture.BOUND); assertEquals(1, released.get());
        } finally {
            exchange.completeExceptionally(new IllegalStateException("test cleanup"));
            threads.shutdownNow(); assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void edgeCloseWaitsForInFlightCreationCleanupAndReleasesItsSlotOnce() throws Exception {
        var model = new SessionFixture.ImmediateModel(); ExecutorService threads = Executors.newFixedThreadPool(2);
        var factoryEntered = new CountDownLatch(1); var allowFactory = new CountDownLatch(1);
        var released = new AtomicInteger(); var transportCloses = new AtomicInteger();
        var transports = InMemoryTransportPair.create();
        try (var fixture = new SessionFixture(model)) {
            AcpAgentTransport delegate = transports.agentTransport();
            AcpAgentTransport transport = (AcpAgentTransport) Proxy.newProxyInstance(AcpAgentTransport.class.getClassLoader(),
                    new Class<?>[] {AcpAgentTransport.class}, (ignored, method, args) -> {
                        if (method.getName().equals("closeGracefully"))
                            return delegate.closeGracefully().doOnSuccess(done -> transportCloses.incrementAndGet());
                        try { return method.invoke(delegate, args); }
                        catch (InvocationTargetException failed) { throw failed.getCause(); }
                    });
            try (var edge = new LongoAcpAgent(transport, (request, key) -> {
                factoryEntered.countDown();
                try {
                    if (!allowFactory.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Factory gate timed out");
                    return fixture.create(key).bind(SessionFixture.stopped(released));
                } catch (Exception failed) { throw new RuntimeException(failed); }
            }, 1, Duration.ofSeconds(5))) {
                edge.start();
                try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(SessionFixture.BOUND).build()) {
                    client.initialize();
                    Future<?> creation = threads.submit(() -> client.newSession(new AcpSchema.NewSessionRequest("/review-workspace")));
                    assertTrue(factoryEntered.await(5, TimeUnit.SECONDS));
                    Future<?> closing = threads.submit(edge::close);
                    awaitClosing(edge);
                    assertFalse(closing.isDone(), "in-flight factory ownership must delay close completion");
                    assertEquals(0, transportCloses.get());
                    allowFactory.countDown();
                    assertThrows(ExecutionException.class, () -> creation.get(5, TimeUnit.SECONDS));
                    closing.get(5, TimeUnit.SECONDS);
                    assertEquals(1, released.get()); assertEquals(1, transportCloses.get());
                    var slots = LongoAcpAgent.class.getDeclaredField("slots"); slots.setAccessible(true);
                    assertEquals(1, ((Semaphore) slots.get(edge)).availablePermits(), "cleanup owns exactly one permit release");
                    // Edge cleanup only detached its borrowed handle; the shared Host still creates Sessions.
                    assertNotNull(fixture.create().handle().ref());
                    edge.close(); assertEquals(1, released.get()); assertEquals(1, transportCloses.get());
                }
            }
        } finally {
            allowFactory.countDown(); threads.shutdownNow(); assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
            transports.closeGracefully().block(SessionFixture.BOUND);
        }
    }

    @Test
    void edgeCloseRejectsAReservedButUnscheduledPromptWithoutInventingAdmission() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        var transports = InMemoryTransportPair.create();
        var scheduled = new CountDownLatch(1);
        var allowScheduling = new CountDownLatch(1);
        var gated = new AtomicBoolean();
        var submits = new AtomicInteger();
        var released = new AtomicInteger();
        var threads = Executors.newFixedThreadPool(2);
        String hook = "acp-close-before-schedule";
        try (var fixture = new SessionFixture(model);
                var edge = new LongoAcpAgent(transports.agentTransport(), (request, key) -> {
                    try {
                        var created = fixture.create(key);
                        var handle = SessionFixture.intercept(created.handle(), (name, args) -> {
                            if (name.equals("submit")) submits.incrementAndGet();
                            return null;
                        });
                        return new AcpSessionBinding(created.receipt(), handle, SessionFixture.stopped(released));
                    } catch (Exception failed) { throw new IllegalStateException(failed); }
                }, 1, SessionFixture.BOUND)) {
            edge.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(SessionFixture.BOUND).build()) {
                client.initialize();
                String session = client.newSession(new AcpSchema.NewSessionRequest("/review-workspace")).sessionId();
                Schedulers.onScheduleHook(hook, task -> {
                    if (task.getClass().getName().endsWith("CallableSubscribeOnSubscription")
                            && gated.compareAndSet(false, true)) {
                        scheduled.countDown();
                        try {
                            if (!allowScheduling.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Scheduling gate timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    return task;
                });
                var pending = threads.submit(() -> client.prompt(new AcpSchema.PromptRequest(
                        session, List.of(new AcpSchema.TextContent("not dispatched")))));
                assertTrue(scheduled.await(5, TimeUnit.SECONDS));
                var closing = threads.submit(edge::close);
                awaitClosing(edge);
                assertFalse(closing.isDone());
                assertEquals(0, submits.get());
                allowScheduling.countDown();
                var failed = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
                var protocol = assertInstanceOf(AcpError.class, failed.getCause());
                assertEquals(AcpErrorCodes.INTERNAL_ERROR, protocol.getCode());
                assertEquals("LONGO_EXECUTION_NOT_STARTED", protocol.getError().message());
                closing.get(5, TimeUnit.SECONDS);
                assertEquals(0, submits.get());
                assertEquals(0, model.requests.size());
                assertEquals(1, released.get());
            }
        } finally {
            allowScheduling.countDown();
            Schedulers.resetOnScheduleHook(hook);
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
            transports.closeGracefully().block(SessionFixture.BOUND);
        }
    }

    private static void awaitClosing(LongoAcpAgent edge) throws Exception {
        var lockField = LongoAcpAgent.class.getDeclaredField("lifecycleLock"); lockField.setAccessible(true);
        var closingField = LongoAcpAgent.class.getDeclaredField("closing"); closingField.setAccessible(true);
        Object lock = lockField.get(edge); long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        do {
            synchronized (lock) { if (closingField.getBoolean(edge)) return; }
            Thread.sleep(1);
        } while (System.nanoTime() < end);
        fail("Global close did not enter its closing state");
    }
}
