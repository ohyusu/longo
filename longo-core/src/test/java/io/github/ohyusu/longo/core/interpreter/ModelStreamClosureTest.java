package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Freezes a real provider callback after it has entered
 * output projection, before it can publish. No elapsed sleep establishes the
 * ordering: the held State monitor and exact BLOCKED stack frame do.
 *
 * <p>The small reflection helper supports both the old lambda sink and the new
 * per-invocation ModelStreamEventProjection sink without a production test hook.
 * The callback ordering is established by monitor ownership, not delays.</p>
 */
class ModelStreamClosureTest {
    @Test
    void responseCompletionDrainsAnAlreadyAcceptedStreamCallback() throws Exception {
        verifyClosure(false);
    }

    @Test
    void cancellationDrainsAnAlreadyAcceptedStreamCallback() throws Exception {
        verifyClosure(true);
    }

    private void verifyClosure(boolean cancel) throws Exception {
        Fixture fixture = new Fixture();
        Thread callback = null;
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        try {
            Consumer<ModelStreamEvent> sink = fixture.sink.get(5, TimeUnit.SECONDS);
            ModelStreamEventProjection.State state = projectionState(sink);
            CountDownLatch callbackStarted = new CountDownLatch(1);
            callback = new Thread(() -> {
                callbackStarted.countDown();
                try {
                    sink.accept(new ModelStreamEvent.OutputTextDelta("candidate"));
                } catch (Throwable failure) {
                    callbackFailure.set(failure);
                }
            }, "model-stream-closure-callback");
            callback.setDaemon(true);
            CompletableFuture<?> terminal = fixture.handle.result().toCompletableFuture();
            synchronized (state) {
                callback.start();
                assertThat(callbackStarted.await(5, TimeUnit.SECONDS)).isTrue();
                awaitBlockedAt(callback, ModelStreamEventProjection.State.class.getName(), "recordOutputText");
                // The callback has already passed the admission check and budget
                // reservation. It owns the new projection monitor, if present.
                if (cancel) {
                    fixture.handle.cancel("test cancellation").toCompletableFuture().get(5, TimeUnit.SECONDS);
                } else {
                    fixture.response.complete(answer());
                }
                awaitProjectionCloseOrPrematureTerminal(fixture.worker.get(), terminal);
                assertThat(terminal.isDone()).as("accepted stream callback must settle before terminal result").isFalse();
            }
            callback.join(5_000);
            assertThat(callback.isAlive()).isFalse();
            assertThat(callbackFailure.get()).isNull();
            // The fixture leaves physical-attempt evidence UNREPORTED, so a
            // post-dispatch cancellation must conservatively retain UNKNOWN.
            assertThat(fixture.handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS).termination())
                .isEqualTo(cancel ? RunTermination.MODEL_OUTCOME_UNKNOWN : RunTermination.COMPLETED);
            assertThat(state.outputText()).isEqualTo("candidate");
            // A callback which starts after closure must not alter the run-wide
            // stream budget or per-turn text, and must not touch the publisher.
            sink.accept(new ModelStreamEvent.OutputTextDelta("late"));
            assertThat(state.outputText()).isEqualTo("candidate");
            assertThat(callbackFailure.get()).isNull();
        } finally {
            // The synchronized block releases State even when the old code fails
            // the assertion. Let its callback finish before closing the fixture.
            fixture.response.complete(answer());
            if (callback != null) {
                callback.join(5_000);
            }
            fixture.close();
        }
    }

    @Test
    void blockedObserverDoesNotHoldTheModelProjectionOrTerminalResult() throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch observerEntered = new CountDownLatch(1);
        CountDownLatch releaseObserver = new CountDownLatch(1);
        ExecutorService callbackExecutor = Executors.newSingleThreadExecutor();
        try {
            fixture.handle.events().subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(AgentEvent event) {
                    observerEntered.countDown();
                    try {
                        if (!releaseObserver.await(10, TimeUnit.SECONDS)) {
                            throw new AssertionError("observer release timed out");
                        }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override
                public void onError(Throwable failure) {}

                @Override
                public void onComplete() {}
            });
            assertThat(observerEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Consumer<ModelStreamEvent> sink = fixture.sink.get(5, TimeUnit.SECONDS);
            callbackExecutor
                .submit(() -> sink.accept(new ModelStreamEvent.OutputTextDelta("candidate")))
                .get(5, TimeUnit.SECONDS);
            fixture.response.complete(answer());
            assertThat(fixture.handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS).termination())
                .isEqualTo(RunTermination.COMPLETED);
        } finally {
            releaseObserver.countDown();
            fixture.response.complete(answer());
            fixture.close();
            callbackExecutor.shutdownNow();
        }
    }

    private static ModelStreamEventProjection.State projectionState(Consumer<ModelStreamEvent> sink)
            throws ReflectiveOperationException {
        ModelStreamEventProjection.State result = null;
        for (Field field : sink.getClass().getDeclaredFields()) {
            if (field.getType() == ModelStreamEventProjection.State.class) {
                field.setAccessible(true);
                if (result != null) {
                    throw new AssertionError("sink owns more than one projection State");
                }
                result = (ModelStreamEventProjection.State) field.get(sink);
            }
        }
        if (result == null) {
            throw new AssertionError("sink has no projection State");
        }
        return result;
    }

    private static void awaitBlockedAt(Thread thread, String className, String method) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (blockedAt(thread, className, method)) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("thread never blocked at " + className + "." + method);
    }

    private static void awaitProjectionCloseOrPrematureTerminal(Thread worker, CompletableFuture<?> terminal) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (terminal.isDone()) {
                throw new AssertionError("run reached a terminal result while an accepted callback was still blocked");
            }
            if (blockedAt(worker, ModelStreamEventProjection.class.getName(), "close")) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("run worker never reached the stream-close barrier");
    }

    private static boolean blockedAt(Thread thread, String className, String method) {
        if (thread == null || thread.getState() != Thread.State.BLOCKED) {
            return false;
        }
        for (StackTraceElement frame : thread.getStackTrace()) {
            if (frame.getClassName().equals(className) && frame.getMethodName().equals(method)) {
                return true;
            }
        }
        return false;
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "done", List.of()));
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicReference<Thread> worker = new AtomicReference<>();
        private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "model-stream-closure-run");
            thread.setDaemon(true);
            worker.set(thread);
            return thread;
        });
        private final CompletableFuture<Consumer<ModelStreamEvent>> sink = new CompletableFuture<>();
        private final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        private final AgentLoopRunner runner;
        private final AgentRunHandle handle;

        private Fixture() {
            AgentModel model = new AgentModel() {
                @Override
                public String id() {
                    return "model-stream-closure";
                }

                @Override
                public ModelCapabilities capabilities() {
                    return ModelCapabilities.minimal();
                }

                @Override
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> stream) {
                    sink.complete(stream);
                    return response;
                }
            };
            Agent agent = Agent.builder().id("model-stream-closure").instructions("Answer").model(model).build();
            runner = new AgentLoopRunner(AgentRunnerOptions.builder().executor(executor).build());
            handle = runner.start(agent, AgentRequest.text("go"));
        }

        @Override
        public void close() {
            try {
                runner.close();
            } finally {
                executor.shutdownNow();
            }
        }
    }
}
