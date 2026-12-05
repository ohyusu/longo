package io.github.ohyusu.longo.process;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessEngine;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ProcessConcurrentCancellationTest {
    @Test
    void aSecondCancellationCannotPublishBeforeTheFirstOwnedCleanup() throws Exception {
        var started = new CountDownLatch(1);
        var releaseWork = new CountDownLatch(1);
        var enteredCancel = new CountDownLatch(1);
        var releaseCancel = new CountDownLatch(1);
        var executor = new GatedExecutor(enteredCancel, releaseCancel);
        ProcessEngine engine = (ProcessEngine) Proxy.newProxyInstance(ProcessEngine.class.getClassLoader(),
                new Class<?>[] {ProcessEngine.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("execute")) throw new AssertionError("Unexpected borrowed engine operation");
                    started.countDown();
                    try {
                        if (!releaseWork.await(5, TimeUnit.SECONDS)) throw new AssertionError("Fixture work was not released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalStateException("Fixture work stopped");
                });
        Thread owner = null;
        try {
            Tool tool = ProcessTools.process("fixture", "fixture", "{\"type\":\"object\"}", EffectKind.READ_ONLY,
                    Duration.ofSeconds(10), engine,
                    ProcessDefinition.inline(ProcessModelType.TBBPM, "ownership.concurrent", "<not-executed/>"), executor);
            var result = tool.handler().execute(
                    new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"),
                            "fixture", ToolInput.json("{}"), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false)).toCompletableFuture();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            var prematurePublication = new AtomicBoolean();
            result.whenComplete((value, failure) -> prematurePublication.set(!executor.task.isCancelled()));
            var cancellation = new FutureTask<>(() -> result.cancel(true));
            owner = new Thread(cancellation, "first-process-cancellation");
            owner.start();
            assertTrue(enteredCancel.await(2, TimeUnit.SECONDS));

            result.cancel(true);
            assertFalse(result.isDone(), "A losing cancellation must not publish before owned cleanup finishes");
            assertFalse(prematurePublication.get());
            releaseCancel.countDown();
            assertTrue(cancellation.get(2, TimeUnit.SECONDS));
            assertTrue(result.isCancelled());
            assertTrue(executor.task.isCancelled());
            assertFalse(prematurePublication.get());
        } finally {
            releaseCancel.countDown();
            releaseWork.countDown();
            if (owner != null) {
                owner.join(2_000);
                if (owner.isAlive()) { owner.interrupt(); owner.join(2_000); }
                assertFalse(owner.isAlive());
            }
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    private static final class GatedExecutor extends ThreadPoolExecutor {
        private final CountDownLatch entered;
        private final CountDownLatch release;
        private volatile Future<?> task;
        private GatedExecutor(CountDownLatch entered, CountDownLatch release) {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
            this.entered = entered;
            this.release = release;
        }
        @Override public Future<?> submit(Runnable runnable) {
            Future<?> admitted = super.submit(runnable);
            task = admitted;
            return new Future<Object>() {
                @Override public boolean cancel(boolean interrupt) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Owned cancellation was not released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    return admitted.cancel(interrupt);
                }
                @Override public boolean isCancelled() { return admitted.isCancelled(); }
                @Override public boolean isDone() { return admitted.isDone(); }
                @Override public Object get() throws InterruptedException, ExecutionException { return admitted.get(); }
                @Override public Object get(long timeout, TimeUnit unit)
                        throws InterruptedException, ExecutionException, TimeoutException {
                    return admitted.get(timeout, unit);
                }
            };
        }
    }
}
