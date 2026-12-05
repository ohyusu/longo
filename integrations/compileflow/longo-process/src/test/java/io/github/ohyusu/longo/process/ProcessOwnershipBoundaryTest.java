package io.github.ohyusu.longo.process;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolExecutionException;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessEngine;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ProcessOwnershipBoundaryTest {
    @Test
    void cancellationReachesTheOwnedTaskBeforeConsumerCallbacks() throws Exception {
        for (boolean interrupt : new boolean[] {false, true}) {
            var executor = new RecordingExecutor();
            var started = new CountDownLatch(1);
            var releaseWork = new CountDownLatch(1);
            var callbackEntered = new CountDownLatch(1);
            var releaseCallback = new CountDownLatch(1);
            var callbackFailure = new AtomicReference<Throwable>();
            ProcessEngine engine = engine(() -> {
                started.countDown();
                try {
                    if (!releaseWork.await(5, TimeUnit.SECONDS)) throw new AssertionError("Fixture work was not released");
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("Fixture process stopped");
            });
            Thread worker = null;
            try {
                var result = invoke(engine, executor);
                assertTrue(started.await(2, TimeUnit.SECONDS));
                result.whenComplete((value, failure) -> {
                    callbackEntered.countDown();
                    try {
                        if (!releaseCallback.await(5, TimeUnit.SECONDS)) throw new AssertionError("Consumer was not released");
                    } catch (Throwable problem) {
                        callbackFailure.set(problem);
                        if (problem instanceof InterruptedException) Thread.currentThread().interrupt();
                    }
                });
                var cancellation = new FutureTask<>(() -> result.cancel(interrupt));
                worker = new Thread(cancellation, "process-tool-cancel");
                worker.start();
                try {
                    assertTrue(callbackEntered.await(2, TimeUnit.SECONDS));
                    assertTrue(executor.submitted.isCancelled(),
                            "The owned executor task must already be cancelled while a consumer callback is blocked");
                    assertFalse(executor.isShutdown(), "The Tool borrows its executor");
                } finally {
                    releaseCallback.countDown();
                }
                assertTrue(cancellation.get(2, TimeUnit.SECONDS));
                assertTrue(result.isCancelled());
                assertNull(callbackFailure.get());
            } finally {
                releaseCallback.countDown();
                releaseWork.countDown();
                if (worker != null) {
                    worker.join(2_000);
                    if (worker.isAlive()) { worker.interrupt(); worker.join(2_000); }
                    assertFalse(worker.isAlive());
                }
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void anAlreadySettledFailureCannotBeReplacedByCancellation() throws Exception {
        var executor = new RecordingExecutor();
        var expected = new IllegalStateException("Fixture failure");
        try {
            var result = invoke(engine(() -> { throw expected; }), executor);
            assertSame(expected, assertThrows(ExecutionException.class,
                    () -> result.get(2, TimeUnit.SECONDS)).getCause());
            assertFalse(result.cancel(true));
            executor.submitted.get(2, TimeUnit.SECONDS);
            assertFalse(executor.submitted.isCancelled());
            assertFalse(executor.isShutdown());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectedAdmissionDoesNotDispatchOrCloseTheBorrowedEngine() throws Exception {
        var executor = new RecordingExecutor();
        executor.shutdown();
        var calls = new AtomicInteger();
        var result = invoke(engine(() -> { calls.incrementAndGet(); return null; }), executor);
        var failure = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS)).getCause();
        assertInstanceOf(ToolExecutionException.class, failure);
        assertEquals("COMPILEFLOW_EXECUTOR_REJECTED", ((ToolExecutionException) failure).errorCode());
        assertEquals(0, calls.get());
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
    }

    @Test
    void interruptedActionKeepsItsPrimaryFailureWhenCancelThrows() throws Exception {
        assertInterruptedAction(true);
    }

    @Test
    void interruptedActionStillRequestsCooperativeCancellation() throws Exception {
        assertInterruptedAction(false);
    }

    private static void assertInterruptedAction(boolean failCancel) throws Exception {
        var source = new CompletableFuture<AgentResult>();
        var resultRequested = new CountDownLatch(1);
        var cancellations = new AtomicInteger();
        var cancellationFailure = new IllegalStateException("Fixture cancellation unavailable");
        AgentRunHandle handle = (AgentRunHandle) Proxy.newProxyInstance(AgentRunHandle.class.getClassLoader(),
                new Class<?>[] {AgentRunHandle.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "result" -> { resultRequested.countDown(); yield source.minimalCompletionStage(); }
                    case "cancel" -> {
                        cancellations.incrementAndGet();
                        if (failCancel) throw cancellationFailure;
                        yield new CompletableFuture<>();
                    }
                    default -> throw new AssertionError("Unexpected run operation: " + method.getName());
                });
        AgentRunner runner = (AgentRunner) Proxy.newProxyInstance(AgentRunner.class.getClassLoader(),
                new Class<?>[] {AgentRunner.class}, (proxy, method, args) -> {
                    if (method.getName().equals("start")) return handle;
                    throw new AssertionError("Unexpected borrowed runner operation: " + method.getName());
                });
        AgentModel model = (AgentModel) Proxy.newProxyInstance(AgentModel.class.getClassLoader(),
                new Class<?>[] {AgentModel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "id" -> "fixture";
                    case "capabilities" -> ModelCapabilities.minimal();
                    default -> throw new AssertionError("No model dispatch is authorized by this fixture");
                });
        var action = new ProcessAgentAction(runner, Agent.builder().id("fixture").instructions("fixture").model(model).build());
        var failure = new AtomicReference<Throwable>();
        var preserved = new AtomicBoolean();
        Thread worker = new Thread(() -> {
            try {
                action.execute(AgentRequest.text("fixture"));
            } catch (Throwable problem) {
                failure.set(problem);
                preserved.set(Thread.currentThread().isInterrupted());
            }
        }, "process-agent-interruption");
        worker.start();
        try {
            assertTrue(resultRequested.await(2, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(2_000);
            assertFalse(worker.isAlive());
            assertTrue(preserved.get(), "Cancellation failure must not clear the caller's interrupt signal");
            assertInstanceOf(IllegalStateException.class, failure.get());
            Throwable primary = failure.get().getCause();
            assertInstanceOf(InterruptedException.class, primary);
            assertArrayEquals(failCancel ? new Throwable[] {cancellationFailure} : new Throwable[0],
                    primary.getSuppressed());
            assertEquals(1, cancellations.get());
            assertFalse(source.isDone(), "Only cooperative run cancellation was requested");
        } finally {
            worker.interrupt();
            worker.join(2_000);
            assertFalse(worker.isAlive());
        }
    }

    private static CompletableFuture<ToolResult> invoke(ProcessEngine engine, RecordingExecutor executor) {
        Tool tool = ProcessTools.process("fixture", "fixture", "{\"type\":\"object\"}", EffectKind.READ_ONLY,
                Duration.ofSeconds(10), engine,
                ProcessDefinition.inline(ProcessModelType.TBBPM, "ownership.fixture", "<not-executed/>"), executor);
        return tool.handler().execute(
                new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"),
                        "fixture", ToolInput.json("{}"), Map.of()),
                new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false)).toCompletableFuture();
    }

    private static ProcessEngine engine(Supplier<Object> execution) {
        return (ProcessEngine) Proxy.newProxyInstance(ProcessEngine.class.getClassLoader(),
                new Class<?>[] {ProcessEngine.class}, (proxy, method, args) -> {
                    if (method.getName().equals("execute")) return execution.get();
                    throw new AssertionError("Unexpected borrowed engine operation: " + method.getName());
                });
    }

    private static final class RecordingExecutor extends ThreadPoolExecutor {
        private volatile Future<?> submitted;
        private RecordingExecutor() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        }
        @Override public Future<?> submit(Runnable task) {
            Future<?> future = super.submit(task);
            submitted = future;
            return future;
        }
    }
}
