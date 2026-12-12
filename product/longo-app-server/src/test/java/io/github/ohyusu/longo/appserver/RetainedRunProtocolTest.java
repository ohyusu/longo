package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.runtime.AppServerRuntime;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunDiffPage;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.appserver.task.CodeRetainedRun;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Timeout(20)
class RetainedRunProtocolTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir
    Path temporary;

    @Test
    void initializationRestoresTheOriginalRunAndDuplicateInputNeverStartsAnotherExecution() throws Exception {
        try (Fixture fixture = new Fixture(temporary)) {
            try (Connection first = fixture.connect()) {
                first.initialize();
                assertThat(first.response("init").path("result").path("retainedRunIds").get(0).stringValue())
                    .isEqualTo(fixture.runner.id().value());
                assertThat(first.observed.get(0).path("id").asString()).isEqualTo("init");
                assertThat(first.observed.get(1).path("params").path("type").asString()).isEqualTo("initialized");
                assertThat(first.event("run/started").get("params").get("runId").stringValue()).isEqualTo(fixture.runner
                    .id()
                    .value());
                first.send("retry", "run/start", fixture.params);
                var reused = first.response("retry").get("result");
                assertThat(reused.get("outcome").stringValue()).isEqualTo("ALREADY_COMMITTED");
                assertThat(reused.get("runId").stringValue()).isEqualTo(fixture.runner.id().value());
                assertThat(fixture.runner.starts).hasValue(1);
                assertThat(fixture.attaches).hasValue(1);
            }
            assertThat(fixture.detaches.get()).isPositive();
            assertThat(fixture.runner.cancellations).hasValue(0);
            assertThat(fixture.runner.result).isNotDone();
            try (Connection second = fixture.connect()) {
                second.initialize();
                assertThat(second.event("run/started").get("params").get("sessionId").stringValue()).isEqualTo(fixture.session.value());
                assertThat(fixture.attaches).hasValue(2);
                assertThat(fixture.runner.starts).hasValue(1);
            }
            assertThat(fixture.runner.cancellations).hasValue(0);
        }
    }

    @Test
    void restoredApprovalBrokerBindsReusableGrantToTheOriginalSession() throws Exception {
        try (Fixture fixture = new Fixture(temporary);
                Connection connection = fixture.connect()) {
            connection.initialize();
            connection.event("run/started");
            var answer = fixture.approvals.request(fixture.approval("approval-1", "call-1"));
            connection.event("approval/requested");
            connection.send("approve", "approval/respond",
                    Map.of("approvalId", "approval-1", "outcome", "APPROVED", "scope", "SESSION", "actor", "test-user",
                            "reason", "Allow this Session"));
            assertThat(connection.response("approve").has("error")).isFalse();
            assertThat(answer.toCompletableFuture().get(5, TimeUnit.SECONDS).outcome())
                .isEqualTo(ApprovalDecision.Outcome.APPROVED);
            connection.send("grants", "approval/grant/list", Map.of("sessionId", fixture.session.value()));
            assertThat(connection.response("grants").get("result").get("grants").size()).isEqualTo(1);
            connection.send("other", "approval/grant/list", Map.of("sessionId", "another-session"));
            assertThat(connection.response("other").get("result").get("grants").size()).isZero();
            var automatic = fixture.approvals.request(fixture.approval("approval-2", "call-2"));
            assertThat(automatic.toCompletableFuture().get(5, TimeUnit.SECONDS).actor()).isEqualTo(
                    "compileflow-session-grant");
            assertThat(fixture.runner.starts).hasValue(1);
        }
    }

    @Test
    void runtimeShutdownAcknowledgesThenDetachesAndClosesHostWithoutCancellingRetainedRun() throws Exception {
        try (Fixture fixture = new Fixture(temporary);
                Connection connection = fixture.connect()) {
            connection.initialize();
            connection.event("run/started");
            connection.send("shutdown", "runtime/shutdown", Map.of());
            assertThat(connection.response("shutdown").get("result").get("accepted").booleanValue()).isTrue();
            connection.awaitStopped();
            assertThat(fixture.hostCloses).hasValue(1);
            assertThat(fixture.detaches.get()).isPositive();
            assertThat(fixture.runner.cancellations).hasValue(0);
            assertThat(fixture.runner.result).isNotDone();
        }
    }

    @Test
    void failedRetainedRunReadsPublishedDiffAndPatchAfterTheLiveWorkspaceCloses() throws Exception {
        assertPublishedTerminalDiff("FAILED");
    }

    @Test
    void cancelledRetainedRunReadsPublishedDiffAndPatchAfterTheLiveWorkspaceCloses() throws Exception {
        assertPublishedTerminalDiff("CANCELLED");
    }

    private void assertPublishedTerminalDiff(String status) throws Exception {
        try (Fixture fixture = new Fixture(temporary);
                Connection connection = fixture.connect()) {
            connection.initialize();
            connection.event("run/started");
            Files.writeString(temporary.resolve("changed.txt"), "Changed content\n");
            connection.send("live-diff", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 0, "maxEntries", 1));
            assertThat(connection.response("live-diff").get("result").get("totalEntries").intValue()).isEqualTo(1);
            var snapshot = fixture.service.workspaceDiffSnapshot();
            var entry = snapshot.entries().get(0);
            fixture.patch = fixture.service.readArtifact(entry.patchUri(), 0, 1_048_576);
            fixture.evidence = new CodeSessionRunEvidence(fixture.session, 1, fixture.runner.id(), Instant.now(),
                    CodeSessionRunEvidence.TerminalType.FAILED,
                    Map.of("changeCount", 1, "changeEvidenceTruncated", false, "runtimeResultAvailable", false,
                            "nativeProcessStatus", status), snapshot.entries());
            fixture.runner.fail(
                    status.equals("CANCELLED")
                    ? new CancellationException("Native cancellation")
                    : new IllegalStateException("Native failure"));
            connection.event("run/failed");
            fixture.workspace.close();
            fixture.retired = true;
            connection.send("terminal-diff", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 0, "maxEntries", 1));
            var diff = connection.response("terminal-diff").get("result");
            assertThat(diff.get("entries").get(0).get("path").stringValue()).isEqualTo("changed.txt");
            assertThat(diff.get("nextCursor").intValue()).isEqualTo(-1);
            assertThat(fixture.storedDiffReads).hasValue(1);
            connection.send("patch", "artifact/read",
                    Map.of("uri", entry.patchUri(), "offset", 0, "maxBytes", AppProtocolLimits.MAX_ARTIFACT_PAGE_BYTES));
            var artifact = connection.response("patch").get("result");
            assertThat(artifact.get("digest").stringValue()).isEqualTo(fixture.patch.digest());
            assertThat(Base64.getDecoder().decode(artifact.get("data").stringValue())).isEqualTo(fixture.patch.bytes());
            assertThat(fixture.storedArtifactReads).hasValue(1);
        }
    }

    @Test
    void missingTerminalEvidenceDoesNotFallBackToAReleasedRetainedWorkspace() throws Exception {
        try (Fixture fixture = new Fixture(temporary);
                Connection connection = fixture.connect()) {
            connection.initialize();
            connection.event("run/started");
            fixture.runner.fail(new IllegalStateException("Native failure"));
            connection.event("run/failed");
            fixture.workspace.close();
            fixture.retired = true;
            connection.send("diff", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 0, "maxEntries", 1));
            assertThat(connection.response("diff").has("error")).isTrue();
            assertThat(fixture.storedDiffReads).hasValue(0);
        }
    }

    @Test
    void terminalTransitionDoesNotSplicePublishedChangesIntoAnAlreadyOpenedLiveDiffPage() throws Exception {
        try (Fixture fixture = new Fixture(temporary);
                Connection connection = fixture.connect()) {
            connection.initialize();
            connection.event("run/started");
            Files.writeString(temporary.resolve("a.txt"), "a\n");
            Files.writeString(temporary.resolve("b.txt"), "b\n");
            connection.send("first", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 0, "maxEntries", 1));
            var first = connection.response("first").get("result");
            assertThat(first.get("totalEntries").intValue()).isEqualTo(2);
            String liveSnapshot = first.get("snapshotId").stringValue();
            assertThat(liveSnapshot).isNotBlank();
            Files.writeString(temporary.resolve("c.txt"), "c\n");
            var snapshot = fixture.service.workspaceDiffSnapshot();
            fixture.evidence = new CodeSessionRunEvidence(fixture.session, 1, fixture.runner.id(), Instant.now(),
                    CodeSessionRunEvidence.TerminalType.FAILED,
                    Map.of("changeCount", 3, "changeEvidenceTruncated", false, "runtimeResultAvailable", false),
                    snapshot.entries());
            fixture.runner.fail(new IllegalStateException("Native failure"));
            connection.event("run/failed");
            fixture.workspace.close();
            fixture.retired = true;
            connection.send("continued", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 1, "maxEntries", 1,
                            "snapshotId", liveSnapshot));
            var continued = connection.response("continued").get("result");
            assertThat(continued.get("entries").get(0).get("path").stringValue()).isEqualTo("b.txt");
            assertThat(continued.get("totalEntries").intValue()).isEqualTo(2);
            assertThat(continued.get("nextCursor").intValue()).isEqualTo(-1);
            assertThat(fixture.storedDiffReads).hasValue(0);
            connection.send("new-first", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 0, "maxEntries", 1));
            var refreshed = connection.response("new-first").get("result");
            assertThat(refreshed.get("totalEntries").intValue()).isEqualTo(3);
            String terminalSnapshot = refreshed.get("snapshotId").stringValue();
            assertThat(terminalSnapshot).isNotBlank().isNotEqualTo(liveSnapshot);
            connection.send("stale", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 1, "maxEntries", 1,
                            "snapshotId", liveSnapshot));
            assertThat(connection.response("stale").has("error")).isTrue();
            connection.send("new-next", "workspace/diff",
                    Map.of("runId", fixture.runner.id().value(), "cursor", 1, "maxEntries", 1,
                            "snapshotId", terminalSnapshot));
            var next = connection.response("new-next").get("result");
            assertThat(next.get("totalEntries").intValue()).isEqualTo(3);
            assertThat(next.get("nextCursor").intValue()).isEqualTo(2);
        }
    }

    static final class Fixture implements AutoCloseable {
        final SessionId session = SessionId.of("original-session");
        final MessageId input = MessageId.of("original-input");
        final RetainedRunner runner = new RetainedRunner();
        final AtomicInteger attaches = new AtomicInteger();
        final AtomicInteger detaches = new AtomicInteger();
        final AtomicInteger hostCloses = new AtomicInteger();
        final AtomicInteger storedDiffReads = new AtomicInteger();
        final AtomicInteger storedArtifactReads = new AtomicInteger();
        final CodeWorkspace workspace;
        final CodeAgentService service;
        final CodeAgentRun run;
        final AppProtocol.RunStartParams params;
        final AgentMessage user;
        volatile ApprovalProvider approvals;
        volatile boolean retired;
        CodeSessionRunEvidence evidence;
        CodeArtifactPage patch;
        final CodeTask task = new CodeTask() {
            @Override
            public CodeAgentService service() {
                if (retired) {
                    throw new AssertionError("Released retained workspace must not be read");
                }
                return service;
            }

            @Override
            public boolean survivesTransportClose() {
                return true;
            }

            @Override
            public void detached() {
                detaches.incrementAndGet();
            }

            @Override
            public void close() {
                /* The retained Host owns resources beyond an observer. */
            }
        };
        final CodeProductHost host = new CodeProductHost() {
            @Override
            public CodeTask open(CodeTaskRequest request) {
                throw new AssertionError("Restore must not open a new task");
            }

            @Override
            public List<RunId> retainedRunIds() {
                return List.of(runner.id());
            }

            @Override
            public Optional<SessionId> retainedRunSession(RunId id) {
                return id.equals(runner.id()) ? Optional.of(session) : Optional.empty();
            }

            @Override
            public Optional<CodeRetainedRun> retainedRun(RunId id, ApprovalProvider provider,
                    CodeQuestionProvider questions) {
                assertThat(id).isEqualTo(runner.id());
                approvals = provider;
                attaches.incrementAndGet();
                return Optional.of(new CodeRetainedRun(session, input, CodeRunIntent.NORMAL, task, run));
            }

            @Override
            public Optional<CodeSessionInputOccurrence> committedSessionInput(SessionId id, MessageId message) {
                return id.equals(session) && message.equals(input)
                        ? Optional.of(new CodeSessionInputOccurrence(runner.id(), user))
                        : Optional.empty();
            }

            @Override
            public Set<CodeProductCapability> capabilities() {
                return Set.of();
            }

            @Override
            public Optional<CodeSessionRunEvidence> exactRunEvidence(SessionId id, RunId runId) {
                assertThat(id).isEqualTo(session);
                assertThat(runId).isEqualTo(runner.id());
                return Optional.ofNullable(evidence);
            }

            @Override
            public Optional<CodeSessionRunDiffPage> sessionRunDiff(SessionId id, long version, RunId runId, int cursor,
                    int maximum) {
                assertThat(id).isEqualTo(session);
                assertThat(runId).isEqualTo(runner.id());
                assertThat(version).isEqualTo(evidence.sessionVersion());
                storedDiffReads.incrementAndGet();
                int end = Math.min(evidence.diffEntries().size(), cursor + maximum);
                return Optional.of(
                        new CodeSessionRunDiffPage(session, version, runId, cursor,
                                evidence.diffEntries().subList(cursor, end),
                                end == evidence.diffEntries().size() ? -1 : end, evidence.diffEntries().size(), false));
            }

            @Override
            public Optional<CodeArtifactPage> sessionRunArtifact(String uri, String digest, long bytes, long offset,
                    int maximum) {
                assertThat(uri).isEqualTo(patch.uri());
                assertThat(digest).isEqualTo(patch.digest());
                assertThat(bytes).isEqualTo(patch.totalBytes());
                assertThat(offset).isZero();
                assertThat(maximum).isGreaterThanOrEqualTo(patch.bytes().length);
                storedArtifactReads.incrementAndGet();
                return Optional.of(patch);
            }

            @Override
            public void close() {
                hostCloses.incrementAndGet();
            }
        };

        Fixture(Path directory) throws IOException {
            workspace = CodeWorkspace.builder(directory).build();
            service = new CodeAgentService(runner, new AgentModel() {
                @Override
                public String id() {
                    return "never-dispatched";
                }

                @Override
                public ModelCapabilities capabilities() {
                    return ModelCapabilities.toolCallingModel();
                }

                @Override
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    throw new AssertionError("Restore must not call a Provider");
                }
            }, workspace);
            var prompt = new AppProtocol.ProductPromptSubmission(1,
                    List.of(
                            new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "Retained input",
                                    "", "", "", Map.of())), List.of(), Map.of());
            params = new AppProtocol.RunStartParams(prompt, input.value(), session.value(), AppProtocol.RunIntent.NORMAL,
                    AppProtocol.RunApprovalPolicy.REQUEST_APPROVAL, AppProtocol.RunCollaborationMode.DEFAULT, "",
                    Map.of());
            user = AppServerRuntime.initialUserMessage(new CodePromptResolution("Retained input", Map.of()), input,
                    params);
            run = service.start(new AgentRequest(List.of(user), Map.of()));
        }

        Connection connect() throws IOException {
            return new Connection(new LongoAppServer("retained-test", host));
        }

        ApprovalRequest approval(String id, String call) {
            Tool tool = Tool
                .builder("write_file")
                .description("Write fixture")
                .effect(EffectKind.WRITE)
                .synchronous((invocation, context) -> ToolResult.success("unused"))
                .build();
            return new ApprovalRequest(id, runner.id(), TurnId.of("original-turn"),
                    new ToolCall(ToolCallId.of(call), "write_file", "{}"), tool.spec(), tool.effectKind(),
                    Duration.ofMinutes(1), "fixture-policy", Instant.now().plusSeconds(60));
        }

        @Override
        public void close() {
            workspace.close();
        }
    }

    private static final class RetainedRunner implements AgentRunner, AgentRunHandle {
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger cancellations = new AtomicInteger();
        final CompletableFuture<AgentResult> result = new CompletableFuture<>();
        final List<Flow.Subscriber<? super AgentEvent>> subscribers = new CopyOnWriteArrayList<>();

        void fail(Throwable failure) {
            result.completeExceptionally(failure);
            subscribers.forEach(Flow.Subscriber::onComplete);
        }

        @Override
        public AgentRunHandle start(Agent agent, AgentRequest request) {
            starts.incrementAndGet();
            return this;
        }

        @Override
        public RunId id() {
            return RunId.of("original-run");
        }

        @Override
        public AgentRunState state() {
            return AgentRunState.PREPARING;
        }

        @Override
        public CompletionStage<AgentResult> result() {
            return result;
        }

        @Override
        public CompletionStage<ControlResult> steer(AgentMessage message) {
            return CompletableFuture.completedFuture(ControlResult.rejected("unsupported"));
        }

        @Override
        public CompletionStage<ControlResult> followUp(AgentMessage message) {
            return steer(message);
        }

        @Override
        public CompletionStage<ControlResult> cancel(String reason) {
            cancellations.incrementAndGet();
            return CompletableFuture.completedFuture(ControlResult.accepted("cancel"));
        }

        @Override
        public void close() {}

        @Override
        public Flow.Publisher<AgentEvent> events() {
            return subscriber -> {
                subscribers.add(subscriber);
                subscriber.onSubscribe(new Flow.Subscription() {
                    boolean sent;

                    @Override
                    public void request(long count) {
                        if (count > 0 && !sent) {
                            sent = true;
                            subscriber.onNext(
                                    new AgentEvent("original-start", id(), 1, Instant.EPOCH, AgentEventCodes.RUN_STARTED,
                                            Optional.empty(), Optional.empty(), Map.of()));
                        }
                    }

                    @Override
                    public void cancel() {
                        sent = true;
                        subscribers.remove(subscriber);
                    }
                });
            };
        }
    }

    private static final class Connection implements AutoCloseable {
        final PipedOutputStream requests = new PipedOutputStream();
        final BlockingQueue<JsonNode> received = new LinkedBlockingQueue<>();
        final List<JsonNode> observed = new ArrayList<>();
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final Future<?> serving;

        Connection(LongoAppServer server) throws IOException {
            PipedInputStream source = new PipedInputStream(requests, 1_048_576);
            serving = executor.submit(() -> {
                try {
                    server.serve(source, new OutputStream() {
                        final ByteArrayOutputStream line = new ByteArrayOutputStream();

                        @Override
                        public synchronized void write(int value) {
                            if (value == '\n') {
                                received.add(JSON.readTree(line.toString(StandardCharsets.UTF_8)));
                                line.reset();
                            } else {
                                line.write(value);
                            }
                        }
                    });
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }

        void initialize() throws Exception {
            send("init", "initialize",
                    Map.of("protocolVersion", "2", "clientVersion", "retained-test", "capabilities",
                            Map.of("assistantDeltas", true, "approvalRequests", true, "questionRequests", true,
                                    "artifactRanges", true, "workspaceDiffPages", true)));
            assertThat(response("init").has("error")).isFalse();
            event("initialized");
        }

        void send(String id, String method, Object params) throws IOException {
            requests.write((JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params",
                            params)) + "\n")
                .getBytes(StandardCharsets.UTF_8));
            requests.flush();
        }

        JsonNode response(String id) throws Exception {
            return matching(frame -> frame.has("id") && id.equals(frame.get("id").stringValue()));
        }

        JsonNode event(String type) throws Exception {
            return matching(frame -> frame.has("method") && frame.get("method").stringValue().equals("run/event")
                    && frame.get("params").get("type").stringValue().equals(type));
        }

        JsonNode matching(Predicate<JsonNode> predicate) throws Exception {
            for (var frame : observed) {
                if (predicate.test(frame)) {
                    return frame;
                }
            }
            for (int count = 0; count < 256; count++) {
                JsonNode frame = received.poll(5, TimeUnit.SECONDS);
                if (frame == null) {
                    if (serving.isDone()) {
                        serving.get();
                    }
                    throw new AssertionError("Protocol response was not observed");
                }
                observed.add(frame);
                if (predicate.test(frame)) {
                    return frame;
                }
            }
            throw new AssertionError("Protocol frame bound exceeded");
        }

        void awaitStopped() throws Exception {
            serving.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            try {
                requests.close();
                awaitStopped();
            } finally {
                executor.shutdownNow();
            }
        }
    }
}
