package io.github.ohyusu.longo.appserver;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Consumer;
import org.junit.jupiter.api.io.TempDir;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.task.CodeRetainedRun;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.nio.file.Files;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.CodeAgentService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Public JSONL lifecycle boundary. The inert Runner never dispatches a Provider or business operation. */
@Timeout(20)
class LateRunStartShutdownTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path temporary;

    @Test
    void shutdownClosesAnUnstartedTaskReturnedAfterHostCloseWithoutStartingIt() throws Exception {
        var host = new ControlledHost(true);
        try (var connection = new Connection(host)) {
            connection.send("start", "run/start", startParams());
            assertTrue(host.openEntered.await(3, TimeUnit.SECONDS), "The original Host open must be entered");
            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());

            // Host close follows the original runs snapshot and bounded dispatcher close.
            // Holding open until this point makes the late-task ownership window deterministic.
            assertTrue(host.hostClosed.await(8, TimeUnit.SECONDS),
                    "Transport close must not interrupt or wait forever for the entered Host call");
            connection.awaitStopped();
            assertTrue(connection.shutdownFlushed.get(), "The shutdown acknowledgement must be physically flushed");
            assertFalse(host.openInterrupted.get(), "Transport does not own the entered Host invocation");
            assertEquals(0, host.starts.get());

            host.releaseOpen.countDown();
            assertTrue(host.taskClosed.await(3, TimeUnit.SECONDS),
                    "A task returned after transport close must enter the original safe cleanup path");
            host.openWorker.get().join(3_000);
            assertFalse(host.openWorker.get().isAlive());
            assertEquals(0, host.starts.get(), "A late Host open result must not start a new Run after shutdown");
            assertEquals(1, host.closes.get(), "The original unstarted task must be closed exactly once");
            assertFalse(host.openInterrupted.get());
            assertFalse(connection.hasResponse("start"), "The retired transport must not publish a late start reply");
        }
    }

    @Test
    void shutdownDuringRunLimitsDoesNotStartTheAlreadyOpenedTask() throws Exception {
        var host = new ControlledHost(false, true);
        try (var connection = new Connection(host)) {
            connection.send("start", "run/start", startParams());
            assertTrue(host.limitsEntered.await(3, TimeUnit.SECONDS),
                    "The task is open but no Run start has been granted");
            assertEquals(0, host.starts.get());
            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());
            assertTrue(host.hostClosed.await(8, TimeUnit.SECONDS));
            connection.awaitStopped();
            assertTrue(connection.shutdownFlushed.get());
            assertFalse(host.limitsInterrupted.get());

            host.releaseLimits.countDown();
            assertTrue(host.taskClosed.await(3, TimeUnit.SECONDS),
                    "The opened task must be safely closed after its last Host read returns");
            host.openWorker.get().join(3_000);
            assertFalse(host.openWorker.get().isAlive());
            assertEquals(0, host.starts.get(), "Shutdown during runLimits must not be followed by a new Run start");
            assertEquals(1, host.closes.get());
            assertFalse(host.limitsInterrupted.get());
            assertFalse(connection.hasResponse("start"));
        }
    }

    @Test
    void aTaskReturnedBeforeShutdownStillReachesItsOriginalStartAndFailureCleanup() throws Exception {
        var host = new ControlledHost(false);
        try (var connection = new Connection(host)) {
            connection.send("start", "run/start", startParams());
            JsonNode response = connection.response("start");
            assertTrue(response.has("error"), response.toString());
            assertTrue(response.get("error").get("message").stringValue().contains("controlled-task-start"));
            assertEquals(1, host.starts.get(), "The fixture must allow ordinary start before shutdown");
            assertTrue(host.taskClosed.await(3, TimeUnit.SECONDS));
            assertEquals(1, host.closes.get());
            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());
            connection.awaitStopped();
            assertEquals(1, host.starts.get());
            assertEquals(1, host.closes.get());
        }
    }

    @Test
    void slowRetainedLookupDoesNotBlockKnownRunCancellationOrShutdown() throws Exception {
        var host = new EnteredStartHost(temporary, false, true);
        host.releaseStart.countDown();
        try (var connection = new Connection(host, () -> {
            host.releaseStart.countDown();
            host.releaseRetained.countDown();
        }, false)) {
            connection.send("start", "run/start", startParams());
            assertTrue(connection.response("start").has("result"));
            connection.send("slow-lookup", "runtime/snapshot", Map.of(
                    "runId", "unattached-slow-run", "snapshotSequence", 0, "cursor", 0, "maxEvents", 1));
            assertTrue(host.retainedEntered.await(3, TimeUnit.SECONDS));

            connection.send("cancel-known", "run/cancel",
                    Map.of("runId", host.runner.id().value(), "reason", "cancel the already attached original"));
            assertTrue(host.runner.cancelEntered.await(2, TimeUnit.SECONDS),
                    "A slow retained Host lookup must not hold the registry lock across another Run's cancellation");
            assertTrue(connection.response("cancel-known").get("result").get("accepted").booleanValue());
            assertEquals(1, host.runner.cancellations.get());
            assertEquals(1, host.releaseRetained.getCount(), "The slow Host lookup is still held");

            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());
            assertTrue(host.hostClosed.await(8, TimeUnit.SECONDS),
                    "Shutdown must close the transport while the unrelated original lookup remains entered");
            connection.awaitStopped();
            assertTrue(connection.shutdownFlushed.get());
            assertTrue(host.taskClosed.await(1, TimeUnit.SECONDS));
            assertEquals(1, host.closes.get());
            assertFalse(host.retainedInterrupted.get());

            host.releaseRetained.countDown();
            host.retainedWorker.get().join(3_000);
            assertFalse(host.retainedWorker.get().isAlive());
            assertFalse(host.retainedInterrupted.get());
            assertFalse(connection.hasResponse("slow-lookup"));
        } finally {
            host.releaseRetained.countDown();
            host.workspace.close();
        }
    }

    @Test
    void oneRetainedOwnerIsSharedAndShutdownReleasesItsFollowerBeforeLateRetirement() throws Exception {
        var host = new SingleRestoreHost(temporary);
        try (var connection = new Connection(host, host.releaseRestore::countDown, false)) {
            connection.send("start", "run/start", startParams());
            assertTrue(connection.response("start").has("result"));
            connection.send("calibrate-control", "run/cancel",
                    Map.of("runId", host.active.runner.id().value(), "reason", "record the original control lane"));
            assertTrue(connection.response("calibrate-control").get("result").get("accepted").booleanValue());
            Thread follower = host.active.runner.cancelWorker.get();
            assertNotNull(follower);

            connection.send("restore-owner", "runtime/snapshot", Map.of(
                    "runId", host.restoredRunner.id().value(), "snapshotSequence", 0, "cursor", 0, "maxEvents", 1));
            assertTrue(host.restoreEntered.await(3, TimeUnit.SECONDS));
            connection.send("restore-follower", "run/cancel",
                    Map.of("runId", host.restoredRunner.id().value(), "reason", "observe the same original restoration"));
            assertTrue(awaitOriginalRestoration(follower),
                    "The calibrated control lane must be observing the original restoration before shutdown");
            assertEquals(1, host.sessionReads.get());
            assertEquals(1, host.restores.get());

            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());
            assertTrue(host.hostClosed.await(8, TimeUnit.SECONDS));
            connection.awaitStopped();
            follower.join(3_000);
            assertFalse(follower.isAlive(), "Closing must release the follower without waiting for the Host owner");
            assertEquals(1, host.releaseRestore.getCount());
            assertFalse(host.restoreInterrupted.get());
            assertEquals(0, host.restoredCloses.get());

            host.releaseRestore.countDown();
            assertTrue(host.restoredClosed.await(3, TimeUnit.SECONDS));
            host.restoreWorker.get().join(3_000);
            assertFalse(host.restoreWorker.get().isAlive());
            assertTrue(connection.shutdownFlushed.get());
            assertEquals(1, host.sessionReads.get());
            assertEquals(1, host.restores.get());
            assertEquals(host.initialSubscriptions, host.restoredRunner.subscriptions.get(),
                    "A candidate returned after closing must not subscribe a new transport observer");
            assertEquals(1, host.restoredRunner.starts.get(), "Restoration must not start another execution");
            assertEquals(0, host.restoredRunner.cancellations.get(), "Durable retirement only detaches");
            assertTrue(host.restoredDetaches.get() >= 1);
            assertEquals(1, host.restoredCloses.get());
            assertEquals(1, host.active.closes.get());
            assertFalse(connection.hasResponse("restore-owner"));
        } finally {
            host.releaseRestore.countDown();
            host.active.workspace.close();
            host.restoredWorkspace.close();
        }
    }

    private static boolean awaitOriginalRestoration(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            boolean originalRestore = false;
            boolean observing = false;
            for (StackTraceElement frame : worker.getStackTrace()) {
                originalRestore |= frame.getClassName().equals(
                        "io.github.ohyusu.longo.appserver.runtime.AppServerRuntime")
                        && frame.getMethodName().equals("restoreRetainedRun");
                observing |= frame.getClassName().equals("java.util.concurrent.CompletableFuture")
                        && frame.getMethodName().equals("join");
            }
            // Public thread observation is only a fixture barrier; no private product field is changed.
            if (originalRestore && observing) return true;
            Thread.sleep(1);
        }
        return false;
    }

    @Test
    void aStartedRunReturnedLateIsCancelledOnlyAfterShutdownAcknowledgement() throws Exception {
        assertLateStartedRunRetirement(false);
    }

    @Test
    void aDurableRunReturnedLateIsDetachedOnlyAfterShutdownAcknowledgement() throws Exception {
        assertLateStartedRunRetirement(true);
    }

    private void assertLateStartedRunRetirement(boolean survivesTransportClose) throws Exception {
        var host = new EnteredStartHost(temporary, survivesTransportClose);
        try (var connection = new Connection(host, host.releaseStart::countDown, true)) {
            connection.send("start", "run/start", startParams());
            assertTrue(host.startEntered.await(3, TimeUnit.SECONDS), "The original start has already been invoked");
            assertEquals(1, host.runner.starts.get());
            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.shutdownFlushEntered.await(3, TimeUnit.SECONDS));
            assertFalse(connection.shutdownFlushed.get());

            host.releaseStart.countDown();
            host.startWorker.get().join(3_000);
            assertFalse(host.startWorker.get().isAlive(), "The entered invocation may return before the ack is flushed");
            assertEquals(0, host.runner.cancellations.get(), "A granted Run must not be cancelled before the shutdown ack");
            assertEquals(0, host.detaches.get(), "A granted Run must not be detached before the shutdown ack");
            assertEquals(0, host.closes.get(), "A granted task must not be closed before the shutdown ack");

            connection.releaseShutdownFlush.countDown();
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());
            assertTrue(host.taskClosed.await(3, TimeUnit.SECONDS), "The late returned task must join shutdown cleanup");
            connection.awaitStopped();
            assertTrue(connection.shutdownFlushed.get());
            assertEquals(survivesTransportClose ? 0 : 1, host.runner.cancellations.get());
            assertTrue(host.detaches.get() >= 1);
            assertEquals(1, host.closes.get());
            assertFalse(host.startInterrupted.get());
            assertFalse(connection.hasResponse("start"));
        } finally {
            host.releaseStart.countDown();
            host.workspace.close();
        }
    }

    private static Map<String, Object> startParams() {
        var part = Map.of("kind", "TEXT", "text", "controlled lifecycle boundary",
                "referenceType", "", "referenceId", "", "referenceLabel", "", "attributes", Map.of());
        return Map.of("prompt", Map.of("version", 1, "parts", List.of(part), "attachments", List.of(),
                        "metadata", Map.of()),
                "inputId", "late-open-input", "sessionId", "", "intent", "NORMAL",
                "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", "DEFAULT",
                "modelProfileId", "", "metadata", Map.of());
    }

    private static final class ControlledHost implements CodeProductHost {
        final CountDownLatch openEntered = new CountDownLatch(1);
        final CountDownLatch releaseOpen;
        final CountDownLatch limitsEntered = new CountDownLatch(1);
        final CountDownLatch releaseLimits;
        final AtomicBoolean limitsInterrupted = new AtomicBoolean();
        final CountDownLatch hostClosed = new CountDownLatch(1);
        final CountDownLatch taskClosed = new CountDownLatch(1);
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final AtomicBoolean openInterrupted = new AtomicBoolean();
        final AtomicReference<Thread> openWorker = new AtomicReference<>();

        ControlledHost(boolean holdOpen) {
            this(holdOpen, false);
        }

        ControlledHost(boolean holdOpen, boolean holdLimits) {
            releaseOpen = new CountDownLatch(holdOpen ? 1 : 0);
            releaseLimits = new CountDownLatch(holdLimits ? 1 : 0);
        }

        @Override
        public RunLimits runLimits() {
            limitsEntered.countDown();
            try {
                if (!releaseLimits.await(12, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Fixture did not release the original Host limits read");
                }
            } catch (InterruptedException interrupted) {
                limitsInterrupted.set(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Original Host limits read was interrupted", interrupted);
            }
            return RunLimits.defaults();
        }

        @Override
        public CodeTask open(CodeTaskRequest request) {
            openWorker.set(Thread.currentThread());
            openEntered.countDown();
            try {
                if (!releaseOpen.await(12, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Fixture did not release the original Host open");
                }
            } catch (InterruptedException interrupted) {
                openInterrupted.set(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Original Host open was interrupted", interrupted);
            }
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    throw new AssertionError("The controlled task never creates a service");
                }

                @Override
                public CodeAgentRun start(AgentRequest request) {
                    starts.incrementAndGet();
                    // Observe the invocation boundary without creating business execution or resources.
                    throw new IllegalStateException("controlled-task-start");
                }

                @Override
                public void close() {
                    closes.incrementAndGet();
                    taskClosed.countDown();
                }
            };
        }

        @Override
        public void close() {
            // Host close is deliberately independent of the returned task, as permitted by the public contract.
            hostClosed.countDown();
        }
    }

    private static final class EnteredStartHost implements CodeProductHost {
        final CountDownLatch startEntered = new CountDownLatch(1);
        final CountDownLatch releaseStart = new CountDownLatch(1);
        final CountDownLatch taskClosed = new CountDownLatch(1);
        final AtomicReference<Thread> startWorker = new AtomicReference<>();
        final AtomicBoolean startInterrupted = new AtomicBoolean();
        final AtomicInteger detaches = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final InertRunner runner = new InertRunner();
        final CodeWorkspace workspace;
        final CodeAgentService service;
        final boolean survivesTransportClose;
        final boolean slowRetainedLookup;
        final CountDownLatch retainedEntered = new CountDownLatch(1);
        final CountDownLatch releaseRetained = new CountDownLatch(1);
        final CountDownLatch hostClosed = new CountDownLatch(1);
        final AtomicReference<Thread> retainedWorker = new AtomicReference<>();
        final AtomicBoolean retainedInterrupted = new AtomicBoolean();

        EnteredStartHost(Path directory, boolean survivesTransportClose) throws IOException {
            this(directory, survivesTransportClose, false);
        }

        EnteredStartHost(Path directory, boolean survivesTransportClose, boolean slowRetainedLookup) throws IOException {
            this.survivesTransportClose = survivesTransportClose;
            this.slowRetainedLookup = slowRetainedLookup;
            workspace = CodeWorkspace.builder(directory).build();
            service = new CodeAgentService(runner, new AgentModel() {
                public String id() { return "never-dispatched"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    throw new AssertionError("Lifecycle verification must not call a Provider");
                }
            }, workspace);
        }

        @Override
        public Optional<SessionId> retainedRunSession(RunId runId) {
            if (slowRetainedLookup && runId.value().equals("unattached-slow-run")) {
                retainedWorker.set(Thread.currentThread());
                retainedEntered.countDown();
                try {
                    if (!releaseRetained.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Fixture did not release the original retained lookup");
                    }
                } catch (InterruptedException interrupted) {
                    retainedInterrupted.set(true);
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Original retained lookup was interrupted", interrupted);
                }
            }
            return Optional.empty();
        }

        @Override
        public void close() {
            hostClosed.countDown();
        }

        @Override
        public CodeTask open(CodeTaskRequest request) {
            return new CodeTask() {
                public CodeAgentService service() { return service; }
                public boolean survivesTransportClose() { return survivesTransportClose; }
                public void detached() { detaches.incrementAndGet(); }

                public CodeAgentRun start(AgentRequest request) {
                    CodeAgentRun original = service.start(request);
                    startWorker.set(Thread.currentThread());
                    startEntered.countDown();
                    try {
                        if (!releaseStart.await(12, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Fixture did not release the entered original start");
                        }
                    } catch (InterruptedException interrupted) {
                        startInterrupted.set(true);
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Original start was interrupted", interrupted);
                    }
                    return original;
                }

                public void close() {
                    closes.incrementAndGet();
                    taskClosed.countDown();
                }
            };
        }
    }

    private static final class SingleRestoreHost implements CodeProductHost {
        final EnteredStartHost active;
        final InertRunner restoredRunner = new InertRunner("one-original-restored-run");
        final CodeWorkspace restoredWorkspace;
        final CodeRetainedRun candidate;
        final int initialSubscriptions;
        final AtomicInteger sessionReads = new AtomicInteger();
        final AtomicInteger restores = new AtomicInteger();
        final AtomicInteger restoredDetaches = new AtomicInteger();
        final AtomicInteger restoredCloses = new AtomicInteger();
        final CountDownLatch restoreEntered = new CountDownLatch(1);
        final CountDownLatch releaseRestore = new CountDownLatch(1);
        final CountDownLatch restoredClosed = new CountDownLatch(1);
        final CountDownLatch hostClosed = new CountDownLatch(1);
        final AtomicReference<Thread> restoreWorker = new AtomicReference<>();
        final AtomicBoolean restoreInterrupted = new AtomicBoolean();
        final SessionId originalSession = SessionId.of("one-original-retained-session");

        SingleRestoreHost(Path directory) throws IOException {
            active = new EnteredStartHost(Files.createDirectories(directory.resolve("active")), false);
            active.releaseStart.countDown();
            restoredWorkspace = CodeWorkspace.builder(Files.createDirectories(directory.resolve("restored"))).build();
            var service = new CodeAgentService(restoredRunner, new AgentModel() {
                public String id() { return "never-dispatched"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    throw new AssertionError("Restoration verification must not call a Provider");
                }
            }, restoredWorkspace);
            var input = MessageId.of("one-original-retained-input");
            var message = AgentMessage.builder(input, MessageRole.USER).text("retained original").build();
            CodeAgentRun original = service.start(new AgentRequest(List.of(message), Map.of()));
            var task = new CodeTask() {
                public CodeAgentService service() { return service; }
                public boolean survivesTransportClose() { return true; }
                public void detached() { restoredDetaches.incrementAndGet(); }
                public void close() {
                    restoredCloses.incrementAndGet();
                    restoredClosed.countDown();
                }
            };
            candidate = new CodeRetainedRun(originalSession, input, CodeRunIntent.NORMAL, task, original);
            initialSubscriptions = restoredRunner.subscriptions.get();
        }

        public CodeTask open(CodeTaskRequest request) { return active.open(request); }

        public Optional<SessionId> retainedRunSession(RunId runId) {
            if (!runId.equals(restoredRunner.id())) return Optional.empty();
            sessionReads.incrementAndGet();
            return Optional.of(originalSession);
        }

        public Optional<CodeRetainedRun> retainedRun(RunId runId, ApprovalProvider approvals,
                CodeQuestionProvider questions) {
            assertEquals(restoredRunner.id(), runId);
            restores.incrementAndGet();
            restoreWorker.set(Thread.currentThread());
            restoreEntered.countDown();
            try {
                if (!releaseRestore.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Fixture did not release the original retained owner");
                }
            } catch (InterruptedException interrupted) {
                restoreInterrupted.set(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Original retained owner was interrupted", interrupted);
            }
            return Optional.of(candidate);
        }

        public void close() { hostClosed.countDown(); }
    }

    private static final class InertRunner implements AgentRunner, AgentRunHandle {
        final CountDownLatch cancelEntered = new CountDownLatch(1);
        final AtomicReference<Thread> cancelWorker = new AtomicReference<>();
        final AtomicInteger subscriptions = new AtomicInteger();
        final RunId identity;
        InertRunner() { this("late-returned-original-run"); }
        InertRunner(String identity) { this.identity = RunId.of(identity); }
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger cancellations = new AtomicInteger();
        final CompletableFuture<AgentResult> result = new CompletableFuture<>();
        public AgentRunHandle start(Agent agent, AgentRequest request) {
            starts.incrementAndGet();
            return this;
        }
        public RunId id() { return identity; }
        public AgentRunState state() { return AgentRunState.PREPARING; }
        public CompletionStage<AgentResult> result() { return result; }
        public CompletionStage<ControlResult> steer(AgentMessage message) {
            return CompletableFuture.completedFuture(ControlResult.rejected("unsupported"));
        }
        public CompletionStage<ControlResult> followUp(AgentMessage message) { return steer(message); }
        public CompletionStage<ControlResult> cancel(String reason) {
            cancellations.incrementAndGet();
            cancelWorker.set(Thread.currentThread());
            cancelEntered.countDown();
            return CompletableFuture.completedFuture(ControlResult.accepted("cancel"));
        }
        public void close() {}
        public Flow.Publisher<AgentEvent> events() {
            return subscriber -> {
                subscriptions.incrementAndGet();
                subscriber.onSubscribe(new Flow.Subscription() {
                    public void request(long count) {}
                    public void cancel() {}
                });
            };
        }
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final Map<String, BlockingQueue<JsonNode>> replies = new ConcurrentHashMap<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicBoolean inputEnded = new AtomicBoolean();
        private final AtomicBoolean shutdownFlushed = new AtomicBoolean();
        private final Runnable release;
        private final CountDownLatch shutdownFlushEntered = new CountDownLatch(1);
        private final CountDownLatch releaseShutdownFlush;
        private final Thread serving;

        Connection(ControlledHost host) throws Exception {
            this(host, () -> {
                host.releaseOpen.countDown();
                host.releaseLimits.countDown();
            }, false);
        }

        Connection(CodeProductHost host, Runnable release, boolean holdShutdownFlush) throws Exception {
            this.release = release;
            releaseShutdownFlush = new CountDownLatch(holdShutdownFlush ? 1 : 0);
            var input = new PipedInputStream(requests, 1_048_576);
            var server = new LongoAppServer("late-start-test", host);
            OutputStream sink = new OutputStream() {
                private final ByteArrayOutputStream line = new ByteArrayOutputStream();
                private String lastResponseId;

                @Override
                public synchronized void write(int value) {
                    if (value != '\n') {
                        line.write(value);
                        return;
                    }
                    JsonNode frame = JSON.readTree(line.toByteArray());
                    line.reset();
                    if (frame.has("id") && frame.get("id").isString()) {
                        lastResponseId = frame.get("id").stringValue();
                        replies.computeIfAbsent(lastResponseId, ignored -> new LinkedBlockingQueue<>()).add(frame);
                    }
                }

                @Override
                public synchronized void flush() throws IOException {
                    if ("stop".equals(lastResponseId)) {
                        shutdownFlushEntered.countDown();
                        try {
                            if (!releaseShutdownFlush.await(5, TimeUnit.SECONDS)) {
                                throw new IOException("Fixture did not release the shutdown acknowledgement");
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                        shutdownFlushed.set(true);
                    }
                }
            };
            serving = new Thread(() -> {
                try {
                    server.serve(input, sink);
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            }, "late-start-shutdown-server");
            serving.setDaemon(true);
            serving.start();
            send("initialize", "initialize", Map.of("protocolVersion", AppProtocol.VERSION,
                    "clientVersion", "late-start-test", "capabilities", Map.of(
                            "assistantDeltas", false, "approvalRequests", false, "questionRequests", false,
                            "artifactRanges", false, "workspaceDiffPages", false)));
            assertTrue(response("initialize").has("result"));
        }

        void send(String id, String method, Map<String, Object> params) throws IOException {
            requests.write(JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", id,
                    "method", method, "params", params)));
            requests.write('\n');
            requests.flush();
        }

        JsonNode response(String id) throws InterruptedException {
            JsonNode response = replies.computeIfAbsent(id, ignored -> new LinkedBlockingQueue<>())
                    .poll(3, TimeUnit.SECONDS);
            assertNotNull(response, () -> "Missing response " + id + "; serve failure=" + failure.get());
            return response;
        }

        boolean hasResponse(String id) {
            BlockingQueue<JsonNode> queue = replies.get(id);
            return queue != null && !queue.isEmpty();
        }

        void awaitStopped() throws InterruptedException {
            serving.join(8_000);
            assertFalse(serving.isAlive(), "The transport did not close within the bounded fixture deadline");
            assertNull(failure.get(), () -> "Serve failed: " + failure.get());
        }

        @Override
        public void close() throws Exception {
            release.run();
            releaseShutdownFlush.countDown();
            if (inputEnded.compareAndSet(false, true)) requests.close();
            awaitStopped();
        }
    }
}
