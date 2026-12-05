package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Deterministic transport ownership races; controlled Run handle, no model, DB or external action. */
@Timeout(20)
class AppServerLateTaskTest {
    @Test
    void aTaskOpenedAfterShutdownIsClosedWithoutStartingNewWork() throws Exception {
        try (Fixture fixture = new Fixture(true, false)) {
            fixture.startRequest();
            assertTrue(fixture.entered.await(3, TimeUnit.SECONDS));
            fixture.shutdownAndAwait();
            fixture.release.countDown();
            fixture.awaitInvocation();
            assertEquals(0, fixture.started.get(), "Transport shutdown must fence a later start on an opened task");
            assertEquals(1, fixture.closed.get(), "A late opened task still owns resources that must be released");
            assertEquals(0, fixture.cancelled.get(), "No Run was admitted to cancel");
        }
    }

    @Test
    void aStartedEphemeralRunReturningAfterShutdownIsCancelledAndClosed() throws Exception {
        try (Fixture fixture = new Fixture(false, false)) {
            fixture.startRequest();
            assertTrue(fixture.entered.await(3, TimeUnit.SECONDS));
            fixture.shutdownAndAwait();
            fixture.release.countDown();
            fixture.awaitInvocation();
            assertEquals(1, fixture.started.get());
            assertEquals(1, fixture.cancelled.get(), "Late ephemeral Run must receive the original close policy");
            assertEquals(1, fixture.closed.get(), "Late started task must not miss the earlier Run-context snapshot");
        }
    }

    @Test
    void aStartedDurableRunReturningAfterShutdownIsDetachedAndClosedWithoutBusinessCancellation() throws Exception {
        try (Fixture fixture = new Fixture(false, true)) {
            fixture.startRequest();
            assertTrue(fixture.entered.await(3, TimeUnit.SECONDS));
            fixture.shutdownAndAwait();
            fixture.release.countDown();
            fixture.awaitInvocation();
            assertEquals(1, fixture.started.get());
            assertEquals(0, fixture.cancelled.get(), "Transport close must not cancel a surviving durable business Run");
            assertTrue(fixture.detached.get() > 0, "The old transport callbacks must be detached");
            assertEquals(1, fixture.closed.get(), "Transport-owned task resources still require release");
        }
    }

    private static final class Fixture implements AutoCloseable {
        private static final JsonMapper JSON = JsonMapper.builder().build();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger started = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();
        private final AtomicInteger detached = new AtomicInteger();
        private final AtomicInteger cancelled = new AtomicInteger();
        private final AtomicInteger hostClosed = new AtomicInteger();
        private final AtomicReference<Thread> invocation = new AtomicReference<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Map<String, BlockingQueue<JsonNode>> replies = new ConcurrentHashMap<>();
        private final PipedOutputStream requests = new PipedOutputStream();
        private final PipedInputStream input;
        private final Thread server;

        private Fixture(boolean holdOpen, boolean survives) throws Exception {
            input = new PipedInputStream(requests, 1_048_576);
            CodeAgentRun run = controlledRun();
            CodeTask task = new CodeTask() {
                @Override public CodeAgentService service() { throw new AssertionError("Controlled start only"); }
                @Override public CodeAgentRun start(AgentRequest request) {
                    started.incrementAndGet();
                    if (!holdOpen) holdInvocation();
                    return run;
                }
                @Override public boolean survivesTransportClose() { return survives; }
                @Override public void detached() { detached.incrementAndGet(); }
                @Override public void close() { closed.incrementAndGet(); }
            };
            var runtime = new AppServerRuntime("late-task-test", new CodeProductHost() {
                @Override public CodeTask open(CodeTaskRequest request) {
                    if (holdOpen) holdInvocation();
                    return task;
                }
                @Override public void close() { hostClosed.incrementAndGet(); }
            });
            OutputStream sink = new OutputStream() {
                private final ByteArrayOutputStream line = new ByteArrayOutputStream();
                @Override public synchronized void write(int value) {
                    if (value == '\n') {
                        JsonNode frame = JSON.readTree(line.toByteArray());
                        line.reset();
                        if (frame.has("id") && frame.get("id").isString())
                            replies.computeIfAbsent(frame.get("id").stringValue(), ignored -> new LinkedBlockingQueue<>(4)).add(frame);
                    } else line.write(value);
                }
            };
            server = new Thread(() -> {
                try { runtime.serve(input, sink); }
                catch (Throwable problem) { failure.set(problem); }
            }, "late-task-test-server");
            server.setDaemon(true);
            server.start();
            send("init", "initialize", Map.of("protocolVersion", "2", "clientVersion", "late-task-test",
                    "capabilities", Map.of("assistantDeltas", false, "approvalRequests", false,
                            "questionRequests", false, "artifactRanges", false, "workspaceDiffPages", false)));
            assertTrue(response("init").has("result"));
        }

        private CodeAgentRun controlledRun() throws Exception {
            AgentRunHandle handle = new AgentRunHandle() {
                @Override public RunId id() { return RunId.of("late-controlled-run"); }
                @Override public AgentRunState state() { return AgentRunState.RUNNING; }
                @Override public Flow.Publisher<AgentEvent> events() {
                    return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                        @Override public void request(long demand) {}
                        @Override public void cancel() {}
                    });
                }
                @Override public CompletionStage<ControlResult> cancel(String reason) {
                    cancelled.incrementAndGet();
                    return CompletableFuture.completedFuture(ControlResult.accepted("controlled cancellation"));
                }
                @Override public CompletionStage<ControlResult> steer(AgentMessage message) { throw new AssertionError(); }
                @Override public CompletionStage<ControlResult> followUp(AgentMessage message) { throw new AssertionError(); }
                @Override public CompletionStage<AgentResult> result() { return new CompletableFuture<>(); }
            };
            // Construct the existing wrapper around a controlled handle; no Runtime scheduler is created.
            var constructor = CodeAgentRun.class.getDeclaredConstructor(AgentRunHandle.class, CompletionStage.class);
            constructor.setAccessible(true);
            return constructor.newInstance(handle, new CompletableFuture<CodeRunOutcome>());
        }

        private void holdInvocation() {
            invocation.set(Thread.currentThread());
            entered.countDown();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("Test did not release authority invocation");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Transport interrupted an entered authority invocation", interrupted);
            }
        }

        private void startRequest() throws Exception {
            Map<String, Object> prompt = Map.of("version", 1, "parts", java.util.List.of(Map.of(
                    "kind", "TEXT", "text", "Controlled late task", "referenceType", "", "referenceId", "",
                    "referenceLabel", "", "attributes", Map.of())), "attachments", java.util.List.of(), "metadata", Map.of());
            send("start", "run/start", Map.of("prompt", prompt, "inputId", "late-input", "sessionId", "",
                    "intent", "NORMAL", "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", "DEFAULT",
                    "modelProfileId", "", "metadata", Map.of()));
        }

        private void shutdownAndAwait() throws Exception {
            send("stop", "runtime/shutdown", Map.of());
            assertTrue(response("stop").get("result").get("accepted").booleanValue());
            server.join(8_000);
            assertFalse(server.isAlive(), "Protocol close must remain bounded while an entered authority owns its call");
            assertNull(failure.get());
            assertEquals(1, hostClosed.get());
            assertEquals(1L, release.getCount(), "Authority must still be held until after the connection closes");
        }

        private void awaitInvocation() throws Exception {
            assertNotNull(invocation.get());
            invocation.get().join(3_000);
            assertFalse(invocation.get().isAlive(), "Owned invocation worker must retire after the authority returns");
            assertNull(failure.get());
        }

        private void send(String id, String method, Map<String, Object> params) throws Exception {
            requests.write(JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params)));
            requests.write('\n');
            requests.flush();
        }

        private JsonNode response(String id) throws Exception {
            JsonNode result = replies.computeIfAbsent(id, ignored -> new LinkedBlockingQueue<>(4)).poll(3, TimeUnit.SECONDS);
            assertNotNull(result, "Missing response " + id + "; server failure " + failure.get());
            return result;
        }

        @Override public void close() throws Exception {
            release.countDown();
            requests.close();
            server.join(8_000);
            input.close();
            if (invocation.get() != null) invocation.get().join(3_000);
            assertFalse(server.isAlive());
        }
    }
}
