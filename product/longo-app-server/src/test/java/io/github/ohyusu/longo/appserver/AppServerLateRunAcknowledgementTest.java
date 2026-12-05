package io.github.ohyusu.longo.appserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real JSONL and CodeTask ownership, with a controlled live Runtime handle and no model execution.
 * Unlike the existing late-after-close test, start returns while the shutdown ACK is still blocked.
 */
@Timeout(25)
class AppServerLateRunAcknowledgementTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path workspacePath;

    @Test
    void lateTaskReturningBeforeTheShutdownAckWaitsForItsRetirementBarrier() throws Exception {
        verifyAcknowledgementOrder(false);
        verifyAcknowledgementOrder(true);
    }

    private void verifyAcknowledgementOrder(boolean survivesTransportClose) throws Exception {
        String mode = survivesTransportClose ? "retained" : "ephemeral";
        var startEntered = new CountDownLatch(1);
        var releaseStart = new CountDownLatch(1);
        var invocation = new AtomicReference<Thread>();
        var starts = new AtomicInteger();
        var closes = new AtomicInteger();
        var detaches = new AtomicInteger();
        var prematureRetirement = new AtomicBoolean();
        var hostClosed = new AtomicBoolean();
        var ackFlushed = new AtomicBoolean();
        var handle = new ControlledRun(ackFlushed, prematureRetirement);
        AgentRunner runner = new AgentRunner() {
            @Override
            public AgentRunHandle start(Agent agent, AgentRequest request) {
                return handle;
            }

            @Override
            public void close() {
                // No execution thread or model is started by this controlled owner.
            }
        };
        Path root = Files.createDirectories(workspacePath.resolve(mode));
        CodeWorkspace workspace = CodeWorkspace.builder(root)
                .artifactDirectory(root.resolve(".artifacts")).build();
        var service = new CodeAgentService(runner, new ScriptedModel("late-ack-" + mode), workspace);
        CodeTask task = new CodeTask() {
            @Override
            public CodeAgentService service() {
                return service;
            }

            @Override
            public boolean survivesTransportClose() {
                return survivesTransportClose;
            }

            @Override
            public CodeAgentRun start(AgentRequest request) {
                starts.incrementAndGet();
                CodeAgentRun run = service.start(request);
                invocation.set(Thread.currentThread());
                startEntered.countDown();
                try {
                    if (!releaseStart.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Fixture did not release the entered start");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Transport interrupted the entered start", interrupted);
                }
                return run;
            }

            @Override
            public void detached() {
                if (!ackFlushed.get()) prematureRetirement.set(true);
                detaches.incrementAndGet();
            }

            @Override
            public void close() {
                if (!ackFlushed.get()) prematureRetirement.set(true);
                closes.incrementAndGet();
                workspace.close();
            }
        };
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                return task;
            }

            @Override
            public void close() {
                hostClosed.set(true);
            }
        };
        try (Connection connection = new Connection(
                new LongoAppServer("late-ack-" + mode, host), ackFlushed, releaseStart::countDown)) {
            connection.send("start", "run/start", Map.of(
                    "prompt", Map.of("version", 1, "parts", List.of(Map.of(
                            "kind", "TEXT", "text", "Deterministic ACK ordering fixture", "referenceType", "",
                            "referenceId", "", "referenceLabel", "", "attributes", Map.of())),
                            "attachments", List.of(), "metadata", Map.of()),
                    "inputId", "late-ack-input-" + mode, "sessionId", "", "intent", "NORMAL",
                    "approvalPolicy", "FULL_ACCESS", "collaborationMode", "DEFAULT",
                    "modelProfileId", "", "metadata", Map.of()));
            assertTrue(startEntered.await(3, TimeUnit.SECONDS), mode + ": start must enter before shutdown");
            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.ackWaiting.await(3, TimeUnit.SECONDS),
                    mode + ": the physical ACK flush must be held");

            // This is a positive completion barrier, not a sleep followed by a zero-count assertion.
            // Once this worker exits, the returned context has traversed the late-registration path.
            releaseStart.countDown();
            Thread worker = invocation.get();
            assertNotNull(worker);
            worker.join(2_000);
            assertFalse(worker.isAlive(), mode + ": the invocation must finish while the ACK is held");
            assertEquals(1L, connection.allowAck.getCount(), mode + ": the ACK must still be held");
            assertFalse(ackFlushed.get(), mode + ": no physical ACK has been published");
            assertFalse(connection.hasResponse("stop"));
            assertEquals(1, starts.get());
            assertEquals(0, handle.cancellations.get(), mode + ": cancel must not precede the ACK");
            assertEquals(0, detaches.get(), mode + ": detach must not precede the ACK");
            assertEquals(0, closes.get(), mode + ": task close must not precede the ACK");
            assertFalse(prematureRetirement.get());

            connection.allowAck.countDown();
            assertTrue(connection.response("stop").path("result").path("accepted").booleanValue());
            connection.awaitStopped();
            assertTrue(ackFlushed.get());
            assertTrue(hostClosed.get());
            assertEquals(survivesTransportClose ? 0 : 1, handle.cancellations.get(),
                    mode + ": preserve the original detach-versus-cancel policy");
            assertTrue(detaches.get() > 0, mode + ": transport callbacks must be detached");
            assertEquals(1, closes.get(), mode + ": ownership must close exactly once");
            assertFalse(prematureRetirement.get(), mode + ": every retirement action must follow the ACK");
        } finally {
            releaseStart.countDown();
            Thread worker = invocation.get();
            if (worker != null) worker.join(3_000);
            runner.close();
            workspace.close();
        }
    }

    private static final class ControlledRun implements AgentRunHandle {
        private final AtomicBoolean ackFlushed;
        private final AtomicBoolean prematureRetirement;
        private final AtomicInteger cancellations = new AtomicInteger();
        private final CompletableFuture<AgentResult> result = new CompletableFuture<>();

        private ControlledRun(AtomicBoolean ackFlushed, AtomicBoolean prematureRetirement) {
            this.ackFlushed = ackFlushed;
            this.prematureRetirement = prematureRetirement;
        }

        @Override
        public RunId id() {
            return RunId.of("controlled-late-ack-run");
        }

        @Override
        public AgentRunState state() {
            return AgentRunState.RUNNING;
        }

        @Override
        public Flow.Publisher<AgentEvent> events() {
            return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long count) {}
                @Override public void cancel() {}
            });
        }

        @Override
        public CompletionStage<ControlResult> steer(AgentMessage message) {
            return CompletableFuture.completedFuture(ControlResult.rejected("Not used by this fixture"));
        }

        @Override
        public CompletionStage<ControlResult> followUp(AgentMessage message) {
            return CompletableFuture.completedFuture(ControlResult.rejected("Not used by this fixture"));
        }

        @Override
        public CompletionStage<ControlResult> cancel(String reason) {
            if (!ackFlushed.get()) prematureRetirement.set(true);
            cancellations.incrementAndGet();
            return CompletableFuture.completedFuture(ControlResult.accepted("Observed cancellation"));
        }

        @Override
        public CompletionStage<AgentResult> result() {
            // Staying nonterminal makes the cancellation oracle independent of model completion timing.
            return result.minimalCompletionStage();
        }
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final PipedInputStream input;
        private final Map<String, BlockingQueue<JsonNode>> replies = new ConcurrentHashMap<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final CountDownLatch ackWaiting = new CountDownLatch(1);
        private final CountDownLatch allowAck = new CountDownLatch(1);
        private final Thread serving;
        private final Runnable releaseOwner;

        private Connection(LongoAppServer server, AtomicBoolean ackFlushed,
                Runnable releaseOwner) throws Exception {
            this.releaseOwner = releaseOwner;
            input = new PipedInputStream(requests, 1_048_576);
            OutputStream output = new OutputStream() {
                private final ByteArrayOutputStream line = new ByteArrayOutputStream();
                private JsonNode pendingFrame;

                @Override
                public synchronized void write(int value) {
                    if (value == '\n') {
                        pendingFrame = JSON.readTree(line.toByteArray());
                        line.reset();
                    } else {
                        line.write(value);
                    }
                }

                @Override
                public synchronized void flush() throws IOException {
                    if (pendingFrame == null) return;
                    JsonNode frame = pendingFrame;
                    pendingFrame = null;
                    if (frame.has("id") && frame.get("id").isString()
                            && "stop".equals(frame.get("id").stringValue())) {
                        ackWaiting.countDown();
                        try {
                            if (!allowAck.await(4, TimeUnit.SECONDS)) {
                                throw new IOException("Fixture did not release the shutdown ACK");
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Shutdown ACK flush was interrupted", interrupted);
                        }
                        ackFlushed.set(true);
                    }
                    if (frame.has("id") && frame.get("id").isString()) {
                        replies.computeIfAbsent(frame.get("id").stringValue(),
                                ignored -> new LinkedBlockingQueue<>(4)).add(frame);
                    }
                }
            };
            serving = new Thread(() -> {
                try {
                    server.serve(input, output);
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            }, "late-ack-order-test-server");
            serving.setDaemon(true);
            serving.start();
            send("initialize", "initialize", Map.of("protocolVersion", AppProtocol.VERSION,
                    "clientVersion", "late-ack-order", "capabilities", Map.of(
                            "assistantDeltas", false, "approvalRequests", false, "questionRequests", false,
                            "artifactRanges", false, "workspaceDiffPages", false)));
            assertTrue(response("initialize").has("result"));
        }

        private void send(String id, String method, Map<String, Object> params) throws IOException {
            requests.write(JSON.writeValueAsBytes(Map.of(
                    "jsonrpc", "2.0", "id", id, "method", method, "params", params)));
            requests.write('\n');
            requests.flush();
        }

        private JsonNode response(String id) throws InterruptedException {
            JsonNode frame = replies.computeIfAbsent(id, ignored -> new LinkedBlockingQueue<>(4))
                    .poll(3, TimeUnit.SECONDS);
            assertNotNull(frame, () -> "Missing response for " + id + "; server failure=" + failure.get());
            return frame;
        }

        private boolean hasResponse(String id) {
            BlockingQueue<JsonNode> queue = replies.get(id);
            return queue != null && !queue.isEmpty();
        }

        private void awaitStopped() throws InterruptedException {
            serving.join(8_000);
            assertFalse(serving.isAlive(), "Owned transport thread did not stop");
            assertNull(failure.get(), () -> "Server failed: " + failure.get());
        }

        @Override
        public void close() throws Exception {
            allowAck.countDown();
            releaseOwner.run();
            requests.close();
            awaitStopped();
            input.close();
        }
    }
}
