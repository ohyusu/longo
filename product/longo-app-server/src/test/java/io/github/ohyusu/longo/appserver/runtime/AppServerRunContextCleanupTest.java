package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import io.github.ohyusu.longo.appserver.task.*;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class AppServerRunContextCleanupTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path temporary;

    @Test
    void detachedFailureStillClosesTheOriginalTaskAndCompletesCleanupExceptionally() throws Exception {
        var detachFailure = new IllegalStateException("controlled detach failure");
        try (var fixture = new Fixture(temporary, detachFailure, null);
                var grants = new SessionApprovalGrants();
                var output = new ProtocolTransport.Writer(new ByteArrayOutputStream(), failure -> {
                    throw new AssertionError("No protocol output is needed", failure);
                })) {
            var approvals = new ApprovalBroker(false, grants, fixture.session.value());
            var questions = new QuestionBroker(false, Clock.systemUTC());
            var projection = new RunEventProjector(fixture.run, fixture.session.value(), false, approvals, questions,
                    ignored -> {}, output, fixture.input, ignored -> {}, Map::of, Map.of());
            var context = new AppServerRunContext(fixture.session.value(), CodeRunIntent.NORMAL, fixture.task,
                    approvals, questions, fixture.run, projection);
            try {
                var cleanup = assertDoesNotThrow(context::closeAsync).toCompletableFuture();
                assertEquals(1, fixture.taskCloses.get(), "The same task must receive its original closeAsync call");
                assertFalse(cleanup.isDone(), "Detach failure must not bypass pending resource ownership release");
                fixture.release.complete(null);
                var failure = assertThrows(ExecutionException.class, () -> cleanup.get(1, TimeUnit.SECONDS));
                assertSame(detachFailure, failure.getCause());
                assertTrue(cleanup.isDone(), "Cleanup must not remain unresolved after its owner has released");
                var repeated = context.closeAsync().toCompletableFuture();
                assertSame(detachFailure, assertThrows(ExecutionException.class,
                        () -> repeated.get(1, TimeUnit.SECONDS)).getCause());
                assertEquals(1, fixture.taskCloses.get());
                assertEquals(1, fixture.detaches.get());
                assertEquals(0, fixture.runner.cancellations.get());
            } finally {
                fixture.release.complete(null);
            }
        }
    }

    @Test
    void failedRetainedProjectionReturnsTheOriginalTaskWithoutCancellingItsRun() throws Exception {
        var presentationFailure = new IllegalStateException("controlled retained presentation failure");
        try (var fixture = new Fixture(temporary, null, presentationFailure)) {
            fixture.release.complete(null);
            var restores = new AtomicInteger();
            var hostCloses = new AtomicInteger();
            CodeProductHost host = new CodeProductHost() {
                @Override public Set<CodeProductCapability> capabilities() { return Set.of(); }
                @Override public CodeTask open(CodeTaskRequest request) {
                    throw new AssertionError("Restoring an original must not open another task");
                }
                @Override public Optional<SessionId> retainedRunSession(RunId runId) {
                    assertEquals(fixture.run.id(), runId);
                    return Optional.of(fixture.session);
                }
                @Override public Optional<CodeRetainedRun> retainedRun(RunId runId,
                        ApprovalProvider approvals, CodeQuestionProvider questions) {
                    assertEquals(fixture.run.id(), runId);
                    restores.incrementAndGet();
                    return Optional.of(new CodeRetainedRun(fixture.session, fixture.input, CodeRunIntent.NORMAL,
                            fixture.task, fixture.run));
                }
                @Override public void close() { hostCloses.incrementAndGet(); }
            };
            try (var connection = new Connection(new AppServerRuntime("cleanup-test", host))) {
                connection.send("init", "initialize", Map.of("protocolVersion", "2", "clientVersion", "cleanup-test",
                        "capabilities", Map.of("assistantDeltas", false, "approvalRequests", false,
                                "questionRequests", false, "artifactRanges", false, "workspaceDiffPages", false)));
                assertFalse(connection.response("init").has("error"));
                connection.send("restore", "run/cancel", Map.of("runId", fixture.run.id().value(), "reason", "fixture"));
                assertTrue(connection.response("restore").has("error"));
                connection.send("shutdown", "runtime/shutdown", Map.of());
                assertFalse(connection.response("shutdown").has("error"));
                connection.awaitStopped();
                assertEquals(1, restores.get(), "One original retained observation must have one attachment attempt");
                assertEquals(1, fixture.presentationReads.get(), "Failure must come from the returned original task");
                assertEquals(1, fixture.taskCloses.get(), "The acquired original task must be returned even without a context");
                assertTrue(fixture.detaches.get() > 0);
                assertEquals(0, fixture.runner.cancellations.get(), "Observer cleanup cannot cancel retained work");
                assertEquals(1, fixture.runner.starts.get(), "Restore must not create another admission");
                assertFalse(fixture.runner.result.isDone());
                assertEquals(1, hostCloses.get());
            }
        }
    }

    @Test
    void startErrorReturnsTheAlreadyOpenedTask() throws Exception {
        assertFailedStartCleanup(false);
    }

    @Test
    void limitsErrorReturnsTheAlreadyOpenedTaskWithoutStartingIt() throws Exception {
        assertFailedStartCleanup(true);
    }

    private void assertFailedStartCleanup(boolean failDuringLimits) throws Exception {
        var starts = new AtomicInteger();
        var taskCloses = new AtomicInteger();
        var hostCloses = new AtomicInteger();
        var failure = new LinkageError("controlled task admission failure");
        CodeProductHost host = new CodeProductHost() {
            @Override public io.github.ohyusu.longo.api.RunLimits runLimits() {
                if (failDuringLimits) throw failure;
                return io.github.ohyusu.longo.api.RunLimits.defaults();
            }
            @Override public CodeTask open(CodeTaskRequest request) {
                return new CodeTask() {
                    @Override public CodeAgentService service() {
                        throw new AssertionError("The failing admission never opens a coding service");
                    }
                    @Override public CodeAgentRun start(AgentRequest ignored) {
                        starts.incrementAndGet();
                        throw failure;
                    }
                    @Override public void close() { taskCloses.incrementAndGet(); }
                };
            }
            @Override public void close() { hostCloses.incrementAndGet(); }
        };
        try (var connection = new Connection(new AppServerRuntime("cleanup-test", host))) {
            connection.send("init", "initialize", Map.of("protocolVersion", "2", "clientVersion", "cleanup-test",
                    "capabilities", Map.of("assistantDeltas", false, "approvalRequests", false,
                            "questionRequests", false, "artifactRanges", false, "workspaceDiffPages", false)));
            assertFalse(connection.response("init").has("error"));
            var part = Map.of("kind", "TEXT", "text", "admission cleanup",
                    "referenceType", "", "referenceId", "", "referenceLabel", "", "attributes", Map.of());
            connection.send("start", "run/start", Map.of(
                    "prompt", Map.of("version", 1, "parts", List.of(part), "attachments", List.of(), "metadata", Map.of()),
                    "inputId", "failed-start-input", "sessionId", "", "intent", "NORMAL",
                    "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", "DEFAULT",
                    "modelProfileId", "", "metadata", Map.of()));
            // The existing dispatcher retires the connection on Error; it does not publish an RPC failure.
            connection.awaitStopped();
            assertEquals(failDuringLimits ? 0 : 1, starts.get());
            assertEquals(1, taskCloses.get(), "An acquired unpublished task must close exactly once after Error");
            assertEquals(1, hostCloses.get());
            assertTrue(connection.responses.stream().noneMatch(frame -> "start".equals(frame.path("id").asString())),
                    "Cleanup must preserve the dispatcher's fatal connection boundary");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final SessionId session = SessionId.of("cleanup-session");
        final MessageId input = MessageId.of("cleanup-input");
        final HeldRunner runner = new HeldRunner();
        final AtomicInteger taskCloses = new AtomicInteger(), detaches = new AtomicInteger(), presentationReads = new AtomicInteger();
        final CompletableFuture<Void> release = new CompletableFuture<>();
        final CodeWorkspace workspace;
        final CodeAgentService service;
        final CodeAgentRun run;
        final CodeTask task;
        Fixture(Path directory, RuntimeException detachFailure, RuntimeException presentationFailure) throws IOException {
            workspace = CodeWorkspace.builder(directory).build();
            service = new CodeAgentService(runner, new AgentModel() {
                @Override public String id() { return "never-called"; }
                @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    throw new AssertionError("Cleanup cannot invoke a provider");
                }
            }, workspace);
            run = service.start(new AgentRequest(List.of(AgentMessage.user(input, "retained original")), Map.of()));
            task = new CodeTask() {
                @Override public CodeAgentService service() { return service; }
                @Override public boolean survivesTransportClose() { return true; }
                @Override public void detached() {
                    detaches.incrementAndGet();
                    if (detachFailure != null) throw detachFailure;
                }
                @Override public Map<String, Object> runPresentationDetails() {
                    presentationReads.incrementAndGet();
                    if (presentationFailure != null) throw presentationFailure;
                    return Map.of();
                }
                @Override public CompletionStage<Void> closeAsync() {
                    taskCloses.incrementAndGet();
                    return release;
                }
                @Override public void close() {
                    throw new AssertionError("Cleanup must use the original asynchronous owner completion");
                }
            };
        }
        @Override public void close() {
            release.complete(null);
            workspace.close();
        }
    }

    private static final class HeldRunner implements AgentRunner, AgentRunHandle {
        final AtomicInteger starts = new AtomicInteger(), cancellations = new AtomicInteger();
        final CompletableFuture<AgentResult> result = new CompletableFuture<>();
        @Override public AgentRunHandle start(Agent agent, AgentRequest request) { starts.incrementAndGet(); return this; }
        @Override public RunId id() { return RunId.of("cleanup-original-run"); }
        @Override public AgentRunState state() { return AgentRunState.PREPARING; }
        @Override public CompletionStage<AgentResult> result() { return result; }
        @Override public CompletionStage<ControlResult> steer(AgentMessage message) {
            return CompletableFuture.completedFuture(ControlResult.rejected("unsupported"));
        }
        @Override public CompletionStage<ControlResult> followUp(AgentMessage message) { return steer(message); }
        @Override public CompletionStage<ControlResult> cancel(String reason) {
            cancellations.incrementAndGet();
            return CompletableFuture.completedFuture(ControlResult.accepted("cancel"));
        }
        @Override public Flow.Publisher<AgentEvent> events() {
            return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                @Override public void request(long count) {}
                @Override public void cancel() {}
            });
        }
        @Override public void close() {}
    }

    private static final class Connection implements AutoCloseable {
        final PipedOutputStream requests = new PipedOutputStream();
        final BlockingQueue<JsonNode> responses = new LinkedBlockingQueue<>(64);
        final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "cleanup-test-connection"); thread.setDaemon(true); return thread;
        });
        final Future<?> serving;
        Connection(AppServerRuntime server) throws IOException {
            var source = new PipedInputStream(requests, 65536);
            serving = executor.submit(() -> {
                try {
                    server.serve(source, new OutputStream() {
                        final ByteArrayOutputStream line = new ByteArrayOutputStream();
                        @Override public synchronized void write(int value) throws IOException {
                            if (value == '\n') {
                                if (!responses.offer(JSON.readTree(line.toString(StandardCharsets.UTF_8))))
                                    throw new IOException("Fixture response bound exceeded");
                                line.reset();
                            } else line.write(value);
                        }
                    });
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
        }
        void send(String id, String method, Object params) throws IOException {
            requests.write((JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", method,
                    "params", params)) + "\n").getBytes(StandardCharsets.UTF_8));
            requests.flush();
        }
        JsonNode response(String id) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (int count = 0; count < 64; count++) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                var frame = responses.poll(remaining, TimeUnit.NANOSECONDS);
                if (frame == null) break;
                if (frame.has("id") && id.equals(frame.path("id").asString())) return frame;
            }
            if (serving.isDone()) serving.get();
            throw new AssertionError("Response not observed: " + id);
        }
        void awaitStopped() throws Exception { serving.get(5, TimeUnit.SECONDS); }
        @Override public void close() throws Exception {
            try { requests.close(); awaitStopped(); }
            finally { executor.shutdownNow(); }
        }
    }
}
