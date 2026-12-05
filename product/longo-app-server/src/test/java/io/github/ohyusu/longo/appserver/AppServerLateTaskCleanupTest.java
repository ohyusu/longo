package io.github.ohyusu.longo.appserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Exercises late product resource ownership through the public JSONL connection. */
@Timeout(20)
class AppServerLateTaskCleanupTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path workspacePath;

    @Test
    void shutdownClosesATaskWhoseStartReturnsAfterTransportClose() throws Exception {
        verifyCleanup(Phase.START_RETURN);
    }

    @Test
    void shutdownClosesATaskWhoseStartFailsAfterTransportClose() throws Exception {
        verifyCleanup(Phase.START_FAILURE);
    }

    @Test
    void shutdownClosesALateOpenedTaskWithoutStartingIt() throws Exception {
        verifyCleanup(Phase.OPEN_RETURN);
    }

    @Test
    void shutdownClosesATaskRegisteredBeforeTheFenceExactlyOnce() throws Exception {
        verifyCleanup(Phase.REGISTERED);
    }

    private void verifyCleanup(Phase phase) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closedTasks = new AtomicInteger();
        var starts = new AtomicInteger();
        var hostClosed = new AtomicBoolean();
        var invocation = new AtomicReference<Thread>();
        CodeWorkspace workspace = CodeWorkspace.builder(workspacePath)
                .artifactDirectory(workspacePath.resolve(".artifacts")).build();
        AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder().build());
        var model = new ScriptedModel("late-start-cleanup").enqueue(ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("late-start-answer"), "Fixture complete", List.of())));
        var service = new CodeAgentService(runner, model, workspace);
        CodeTask task = new CodeTask() {
            @Override
            public CodeAgentService service() {
                return service;
            }

            @Override
            public CodeAgentRun start(AgentRequest request) {
                starts.incrementAndGet();
                CodeAgentRun run = service.start(request);
                if (phase != Phase.OPEN_RETURN) awaitRelease(entered, release, invocation);
                if (phase == Phase.START_FAILURE) throw new IllegalStateException("Controlled late start failure");
                return run;
            }

            @Override
            public void close() {
                closedTasks.incrementAndGet();
                runner.close();
                workspace.close();
            }
        };
        CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                if (phase == Phase.OPEN_RETURN) awaitRelease(entered, release, invocation);
                return task;
            }

            @Override
            public void close() {
                hostClosed.set(true);
            }
        };
        try (Connection connection = new Connection(new LongoAppServer("late-start-cleanup", host))) {
            connection.send("start", "run/start", Map.of(
                    "prompt", Map.of("version", 1, "parts", List.of(Map.of(
                            "kind", "TEXT", "text", "Deterministic cleanup fixture", "referenceType", "",
                            "referenceId", "", "referenceLabel", "", "attributes", Map.of())),
                            "attachments", List.of(), "metadata", Map.of()),
                    "inputId", "late-start-input", "sessionId", "", "intent", "NORMAL",
                    "approvalPolicy", "FULL_ACCESS", "collaborationMode", "DEFAULT",
                    "modelProfileId", "", "metadata", Map.of()));
            assertTrue(entered.await(3, TimeUnit.SECONDS), "The product task must enter before shutdown");
            if (phase == Phase.REGISTERED) {
                release.countDown();
                assertTrue(connection.response("start").has("result"));
            }
            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());
            connection.awaitStopped();
            assertTrue(hostClosed.get());
            if (phase != Phase.REGISTERED) {
                assertEquals(1L, release.getCount(),
                        "Transport close must remain bounded without interrupting the owner");
            }

            release.countDown();
            invocation.get().join(3_000);
            assertFalse(invocation.get().isAlive(), "The owned invocation worker must retire");
            assertEquals(1, closedTasks.get(),
                    "Every opened product task must release its resources exactly once");
            assertEquals(phase == Phase.OPEN_RETURN ? 0 : 1, starts.get(),
                    "A task returned by open after shutdown must never start a new run");
        } finally {
            release.countDown();
            Thread worker = invocation.get();
            if (worker != null) worker.join(3_000);
            runner.close();
            workspace.close();
        }
    }

    private static void awaitRelease(CountDownLatch entered, CountDownLatch release,
            AtomicReference<Thread> invocation) {
        invocation.set(Thread.currentThread());
        entered.countDown();
        try {
            if (!release.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Fixture did not release the entered owner");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Transport interrupted the entered owner", interrupted);
        }
    }

    private enum Phase {
        OPEN_RETURN, START_RETURN, START_FAILURE, REGISTERED
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final Map<String, BlockingQueue<JsonNode>> replies = new ConcurrentHashMap<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread serving;

        Connection(LongoAppServer server) throws Exception {
            PipedInputStream input = new PipedInputStream(requests, 1_048_576);
            OutputStream output = new OutputStream() {
                private final ByteArrayOutputStream line = new ByteArrayOutputStream();

                @Override
                public synchronized void write(int value) {
                    if (value != '\n') {
                        line.write(value);
                        return;
                    }
                    JsonNode frame = JSON.readTree(line.toByteArray());
                    line.reset();
                    if (frame.has("id") && frame.get("id").isString()) {
                        replies.computeIfAbsent(frame.get("id").stringValue(),
                                ignored -> new LinkedBlockingQueue<>()).add(frame);
                    }
                }
            };
            serving = new Thread(() -> {
                try {
                    server.serve(input, output);
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            }, "late-task-cleanup-test");
            serving.setDaemon(true);
            serving.start();
            send("initialize", "initialize", Map.of("protocolVersion", AppProtocol.VERSION,
                    "clientVersion", "late-start-cleanup", "capabilities", Map.of(
                            "assistantDeltas", false, "approvalRequests", false, "questionRequests", false,
                            "artifactRanges", false, "workspaceDiffPages", false)));
            assertTrue(response("initialize").has("result"));
        }

        void send(String id, String method, Map<String, Object> params) throws IOException {
            requests.write(JSON.writeValueAsString(Map.of(
                    "jsonrpc", "2.0", "id", id, "method", method, "params", params))
                    .getBytes(StandardCharsets.UTF_8));
            requests.write('\n');
            requests.flush();
        }

        JsonNode response(String id) throws InterruptedException {
            JsonNode response = replies.computeIfAbsent(id, ignored -> new LinkedBlockingQueue<>())
                    .poll(3, TimeUnit.SECONDS);
            assertNotNull(response, () -> "Missing response for " + id + "; failure=" + failure.get());
            return response;
        }

        void awaitStopped() throws InterruptedException {
            serving.join(8_000);
            assertFalse(serving.isAlive(), "Transport close exceeded its bounded budget");
            assertNull(failure.get(), () -> "Server failed: " + failure.get());
        }

        @Override
        public void close() throws Exception {
            requests.close();
            awaitStopped();
        }
    }
}
