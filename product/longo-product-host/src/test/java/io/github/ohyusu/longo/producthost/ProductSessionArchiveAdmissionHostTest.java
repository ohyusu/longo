package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertAll;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Timeout(30)
class ProductSessionArchiveAdmissionHostTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void archivingFromAnotherHostPreservesTheAdmittedTaskAndItsHistory(
            boolean knownContextWindow, boolean toolRound) throws Exception {
        ProductHostConfiguration configuration = configuration(knownContextWindow);
        Path workspace = configuration.workspace();
        SessionId sessionId = SessionId.of("active-task");
        BlockingModel model = new BlockingModel();
        try (LongoCodeProductHost running = new LongoCodeProductHost(configuration, model);
             LongoCodeProductHost directory = new LongoCodeProductHost(configuration, model);
             var task = running.open(request(sessionId))) {
            var run = task.start(AgentRequest.text("Explain the workspace without changing it"));
            try {
                assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
                assertThat(directory.sessions(10)).extracting(summary -> summary.sessionId()).contains(sessionId);
                assertThat(directory.archiveSession(sessionId, true)).isTrue();
                model.response.complete(toolRound
                        ? ModelResponse.completed(AgentMessage.assistant(MessageId.of("read-request"), "",
                                List.of(new ToolCall(ToolCallId.of("read-call"), "read_file",
                                        "{\"path\":\"README.md\"}"))))
                        : answer());
                AtomicReference<CodeRunOutcome> completed = new AtomicReference<>();
                Throwable runFailure = catchThrowable(() -> completed.set(
                        run.outcome().toCompletableFuture().get(10, TimeUnit.SECONDS)));
                assertArchivedOpenRejected(directory, sessionId);
                assertThat(directory.archiveSession(sessionId, false)).isTrue();
                var transcript = directory.sessionTranscript(sessionId, -1, 0, 10).orElseThrow();
                var evidence = directory.sessionRunEvidence(sessionId, -1, 0, 10).orElseThrow();
                assertAll(
                        () -> assertThat(runFailure).as("the admitted task can still finish committing its journal").isNull(),
                        () -> assertThat(completed.get()).isNotNull().satisfies(outcome -> {
                            assertThat(outcome.runtimeResult().termination()).isEqualTo(RunTermination.COMPLETED);
                            assertThat(outcome.status()).as(outcome.reasonCode()).isEqualTo(CodeRunOutcome.Status.ANSWERED);
                        }),
                        () -> assertThat(transcript.items()).last().satisfies(item -> {
                            assertThat(item.messageId()).isEqualTo(MessageId.of("answer"));
                            assertThat(item.content()).isEqualTo("The workspace has a README");
                        }),
                        () -> assertThat(evidence.items()).singleElement().satisfies(item -> {
                            assertThat(item.terminalType()).isEqualTo(CodeSessionRunEvidence.TerminalType.COMPLETED);
                            assertThat(item.data()).containsEntry("status", "ANSWERED");
                        }));
            } finally {
                model.response.complete(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("cleanup-answer"), "Finished", List.of())));
                task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void archivingDuringAutomaticCompactionPreservesCheckpointPublication() throws Exception {
        ProductHostConfiguration configuration = configuration(true);
        SessionId sessionId = SessionId.of("compacting-task");
        ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(),
                configuration.workspace(), configuration.modelProfile());
        List<SessionEntry> history = new ArrayList<>();
        for (int turn = 0; turn < 8; turn++) {
            RunId runId = RunId.of("prior-" + turn);
            history.add(new SessionEntry(history.size() + 1L, runId,
                    AgentMessage.user(MessageId.of("prior-input-" + turn), "Earlier request: " + "修".repeat(50_000)),
                    Instant.parse("2026-08-28T00:00:00Z").plusSeconds(turn * 2L), Map.of()));
            history.add(new SessionEntry(history.size() + 1L, runId,
                    AgentMessage.assistant(MessageId.of("prior-answer-" + turn),
                            "Earlier answer: " + "证".repeat(50_000), List.of()),
                    Instant.parse("2026-08-28T00:00:01Z").plusSeconds(turn * 2L), Map.of()));
        }
        sessions.append(sessionId, 0, history).toCompletableFuture().join();
        BlockingModel model = new BlockingModel();
        try (LongoCodeProductHost running = new LongoCodeProductHost(configuration, model);
             LongoCodeProductHost directory = new LongoCodeProductHost(configuration, model);
             var task = running.open(request(sessionId))) {
            var run = task.start(AgentRequest.text("Continue the same task"));
            try {
                assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(model.firstRequest.get().tools()).as("the blocked call is automatic compaction").isEmpty();
                assertThat(directory.archiveSession(sessionId, true)).isTrue();
                model.response.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("summary"),
                        "Keep the original task and continue the latest request.", List.of())));
                CodeRunOutcome outcome = run.outcome().toCompletableFuture().get(10, TimeUnit.SECONDS);
                assertThat(outcome.runtimeResult().termination()).isEqualTo(RunTermination.COMPLETED);
                assertThat(outcome.status()).as(outcome.reasonCode()).isEqualTo(CodeRunOutcome.Status.ANSWERED);
                var checkpoint = sessions.conversationCompaction(sessionId).orElseThrow();
                assertThat(checkpoint.revision()).isEqualTo(1);
                assertThat(checkpoint.summary()).contains("Keep the original task");
                assertArchivedOpenRejected(directory, sessionId);
                assertThat(directory.archiveSession(sessionId, false)).isTrue();
                assertThat(directory.sessionTranscript(sessionId, -1, 0, 1).orElseThrow().items())
                        .singleElement().satisfies(item -> assertThat(item.messageId()).isEqualTo(MessageId.of("answer")));
            } finally {
                model.response.complete(answer());
                task.closeAsync().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    private ProductHostConfiguration configuration(boolean knownContextWindow) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Files.writeString(workspace.resolve("README.md"), "A fixture workspace\n");
        return ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", knownContextWindow ? "deepseek" : "openai",
                "LONGO_MODEL", knownContextWindow ? "deepseek-v4-flash" : "fixture-model",
                knownContextWindow ? "DEEPSEEK_API_KEY" : "OPENAI_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", temporary.resolve("sessions").toString()), workspace);
    }

    private static CodeTaskRequest request(SessionId sessionId) {
        return CodeTaskRequest.normal(ignored -> CompletableFuture.completedFuture(new ApprovalDecision(
                ApprovalDecision.Outcome.REJECTED, "fixture", "No effects requested", Instant.now())), sessionId);
    }

    private static void assertArchivedOpenRejected(LongoCodeProductHost host, SessionId sessionId) {
        assertThatThrownBy(() -> {
            try (var ignored = host.open(request(sessionId))) {
                throw new AssertionError("An archived task must not be admitted");
            }
        }).isInstanceOf(IllegalStateException.class).hasMessageContaining("archived");
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(
                MessageId.of("answer"), "The workspace has a README", List.of()));
    }

    private static final class BlockingModel implements AgentModel {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<ModelRequest> firstRequest = new AtomicReference<>();

        @Override public String id() { return "archive-admission-fixture"; }
        @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            if (calls.getAndIncrement() == 0) {
                firstRequest.set(request);
                entered.countDown();
                return response;
            }
            return CompletableFuture.completedFuture(answer());
        }
    }
}
