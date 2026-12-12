package io.github.ohyusu.longo.code;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import io.github.ohyusu.longo.code.workspace.CodeWorkspaceTest;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.Status;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.VerificationAttemptOutcome;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.VerificationRelation;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

class CodeAgentServiceTest {
    @TempDir
    Path root;

    @Test
    void publicProductEvidenceRejectsUnboundOrForgedFacts() {
        assertThatThrownBy(() -> new CodeRunOutcome.ChangeSet(Map.of("../outside", "0".repeat(64)), false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("workspace-relative");
        assertThatThrownBy(() -> new CodeRunOutcome.ArtifactEvidence("artifact://not-an-id", "stdout", "call", "", 0,
                false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("artifact identity");
        assertThatThrownBy(() -> new CodeRunOutcome.ArtifactEvidence("artifact://0123456789abcdef0123456789abcdef",
                "stdout", "", "d".repeat(64), 0, false))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Tool call");
        assertThatThrownBy(() -> new CodeRunOutcome.VerificationReport(true, VerificationRelation.CURRENT,
                "JAVA_COMPILE", "1".repeat(64), "2".repeat(64), "3".repeat(64), List.of("src"), true, true, List.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("current workspace");
    }

    @Test
    void compileOnlyBuildEvidenceCannotDeliverSourceChanges() {
        assertThat(CodeDeliveryEvidence.validationCoversChanges("MAVEN_COMPILE", List.of("module"),
                Set.of("module/src/main/java/Changed.java")))
            .isFalse();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("GRADLE_COMPILE", List.of("module"),
                Set.of("module/src/main/kotlin/Changed.kt")))
            .isFalse();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("MAVEN_COMPILE", List.of("module"),
                Set.of("module/pom.xml")))
            .isTrue();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("GRADLE_COMPILE", List.of("module"),
                Set.of("module/README.md")))
            .isTrue();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("MAVEN_COMPILE", List.of("module"),
                Set.of("other/src/main/java/Changed.java")))
            .isFalse();
    }

    @Test
    void verificationRequiresACompatibleVerifierAndActualPaths() {
        assertThat(CodeDeliveryEvidence.validationCoversChanges("NODE_TEST", List.of("."), Set.of("Main.java"))).isFalse();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("GIT_DIFF_CHECK", List.of("."), Set.of("new.md"))).isFalse();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("GIT_DIFF_CHECK", List.of("a.md"), Set.of("a.md"))).isTrue();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("GIT_DIFF_CHECK", List.of("a.md"),
                Set.of("a.md", "b.md"))).isFalse();
    }

    @Test
    void conventionalNodeTestCoversTheWorkspaceButArbitraryNodeExecutionDoesNot() {
        assertThat(CodeDeliveryEvidence.validationCoversChanges("NODE_TEST", List.of("."),
                Set.of("engine.js", "index.html", "style.css")))
            .isTrue();
        assertThat(CodeDeliveryEvidence.validationCoversChanges("NONE", List.of("."), Set.of("engine.js"))).isFalse();
    }

    @Test
    void runtimeCompletionWithoutAChangeIsAnAnsweredNonDelivery() throws Exception {
        ScriptedModel model = new ScriptedModel("no-change").enqueue(finalTurn("m1", "Everything is done"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeRunOutcome outcome = service.run(AgentRequest.text("Fix the repository"));

            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
            assertThat(outcome.reasonCode()).isEqualTo("code.answered");
            assertThat(outcome.changes().present()).isFalse();
            assertThat(outcome.verification().required()).isFalse();
            assertThat(outcome.verification().relation()).isEqualTo(VerificationRelation.NONE);
            assertThat(outcome.verification().kind()).isEqualTo("NONE");
            assertThat(outcome.verification().commandDigest()).isEmpty();
            assertThat(outcome.verification().workspaceDigest()).isEmpty();
            assertThat(outcome.verification().currentWorkspaceDigest()).isNotEmpty();
            assertThat(outcome.verification().scopePaths()).isEmpty();
            assertThat(outcome.runtimeResult().text()).isEqualTo("Everything is done");
            assertThatThrownBy(() -> new CodeRunOutcome(Status.COMPLETED, "code.completed", "forged",
                    outcome.runtimeResult(), outcome.changes(), outcome.verification(), outcome.execution(),
                    outcome.artifacts()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("COMPLETED requires");
            assertThatThrownBy(() -> new CodeRunOutcome(Status.ANSWERED, "code.answered", "forged",
                    outcome.runtimeResult(), new CodeRunOutcome.ChangeSet(Map.of("forged.java", "a".repeat(64)), false),
                    outcome.verification(), outcome.execution(), outcome.artifacts()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ANSWERED requires");
            CodeRunOutcome.VerificationReport incompleteNoChange = new CodeRunOutcome.VerificationReport(false,
                    VerificationRelation.NONE, "NONE", "", "", outcome.verification().currentWorkspaceDigest(),
                    List.of(), true, false, List.of());
            assertThatThrownBy(() -> new CodeRunOutcome(Status.ANSWERED, "code.answered", "forged incomplete evidence",
                    outcome.runtimeResult(), outcome.changes(), incompleteNoChange, outcome.execution(),
                    outcome.artifacts()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ANSWERED requires");
        }
    }

    @Test
    void explicitChangeCanRecoverAStaleEditWithoutInferringDeliveryFromTheModel() throws Exception {
        Path file = root.resolve("Value.txt");
        Files.writeString(file, "before\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(file));
        ScriptedModel model = new ScriptedModel("stale-edit")
            .enqueue(toolTurn("m1", call("bad", "apply_patch", patch("Value.txt", "0".repeat(64), "before", "after"))))
            .enqueue(finalTurn("m2", "Done"))
            .enqueue(toolTurn("m3", call("read", "read_file", Map.of("path", "Value.txt"))))
            .enqueue(toolTurn("m4", call("fix", "apply_patch", patch("Value.txt", hash, "before", "after"))))
            .enqueue(finalTurn("m5", "Updated Value.txt; not verified."));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder()
                        .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty())).build())) {
            CodeRunOutcome outcome = new CodeAgentService(runner, model, workspace).run(changeRequest());
            assertThat(Files.readString(file)).isEqualTo("after\n");
            assertThat(model.requests()).hasSize(5);
            assertThat(model.requests().get(2).messages()).anySatisfy(message ->
                    assertThat(message.metadata()).containsEntry("finalization.reason-code",
                            CodeVerificationFinalizationGate.WORKSPACE_CHANGE_REASON));
            assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
        }
    }

    @Test
    void alreadySatisfiedChangeCanCiteReadEvidenceAndFinishWithoutWriting() throws Exception {
        Files.writeString(root.resolve("Value.txt"), "after\n");
        ScriptedModel model = new ScriptedModel("already-satisfied")
            .enqueue(toolTurn("m1", call("read", "read_file", Map.of("path", "Value.txt"))))
            .enqueue(finalTurn("m2", "Finished."))
            .enqueue(finalTurn("m3", "Value.txt already contains after; the requested state is present."));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder()
                        .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty())).build())) {
            CodeRunOutcome outcome = new CodeAgentService(runner, model, workspace).run(changeRequest());
            assertThat(model.requests()).hasSize(3);
            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
            assertThat(outcome.reasonCode()).isEqualTo("code.requested-change-not-observed");
            assertThat(outcome.runtimeResult().text()).contains("already contains after");
            assertThat(Files.readString(root.resolve("Value.txt"))).isEqualTo("after\n");
        }
    }

    @Test
    void changeMetadataDoesNotOverrideReadOnlyHostOrToolDenial() throws Exception {
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder()
                        .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty(), false)).build())) {
            ScriptedModel readOnly = new ScriptedModel("plan").enqueue(finalTurn("m1", "Proposed plan"));
            assertThat(new CodeAgentService(runner, readOnly, workspace).run(changeRequest()).status()).isEqualTo(Status.ANSWERED);
            assertThat(readOnly.requests()).hasSize(1);
        }
        Files.writeString(root.resolve("Value.txt"), "before\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(root.resolve("Value.txt")));
        ScriptedModel deny = new ScriptedModel("denied")
            .enqueue(toolTurn("m1", call("write", "apply_patch", patch("Value.txt", hash, "before", "after"))));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder()
                        .toolAdmissionGate(context -> CompletableFuture.completedFuture(
                                AdmissionDecision.reject("test.denied", "Edit denied")))
                        .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty())).build())) {
            var result = new CodeAgentService(runner, deny, workspace).run(changeRequest()).runtimeResult();
            assertThat(result.termination()).isEqualTo(RunTermination.REJECTED);
            assertThat(deny.requests()).hasSize(1);
            assertThat(Files.readString(root.resolve("Value.txt"))).isEqualTo("before\n");
        }
    }

    @Test
    void changeReminderStaysInsideTheOriginalProviderBudget() throws Exception {
        ScriptedModel model = new ScriptedModel("budget").enqueue(finalTurn("m1", "Done"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder()
                        .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty())).build())) {
            var request = changeRequest().withLimits(RunLimits.builder().maxProviderTurns(1).build());
            var result = new CodeAgentService(runner, model, workspace).run(request).runtimeResult();
            assertThat(result.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(model.requests()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void newUserControlSupersedesTheOriginalChangeRequest(boolean cancel) throws Exception {
        var entered = new CountDownLatch(1);
        var first = new CompletableFuture<ModelResponse>();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        AgentModel model = new AgentModel() {
            public String id() { return "controlled-change"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request,
                    ModelCallContext context, Consumer<ModelStreamEvent> events) {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown();
                    return first;
                }
                return CompletableFuture.completedFuture(finalTurn("answer", "Here is the requested explanation."));
            }
        };
        Files.writeString(root.resolve("Value.txt"), "before\n");
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder()
                        .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty())).build())) {
            var run = new CodeAgentService(runner, model, workspace).start(changeRequest());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            if (cancel) {
                run.cancel("User stopped work").toCompletableFuture().join();
            } else {
                run.steer(AgentMessage.user(MessageId.of("steering"), "Just explain; do not change the file."))
                    .toCompletableFuture().join();
            }
            first.complete(toolTurn("inspect", call("read", "read_file", Map.of("path", "Value.txt"))));
            var result = run.await().runtimeResult();
            assertThat(result.termination()).isEqualTo(cancel ? RunTermination.MODEL_OUTCOME_UNKNOWN : RunTermination.COMPLETED);
            assertThat(calls.get()).isEqualTo(cancel ? 1 : 2);
            assertThat(result.messages()).noneMatch(message -> CodeVerificationFinalizationGate.WORKSPACE_CHANGE_REASON
                    .equals(message.metadata().get("finalization.reason-code")));
            assertThat(Files.readString(root.resolve("Value.txt"))).isEqualTo("before\n");
        }
    }

    @Test
    void providerFailureAfterTheReminderRetainsItsFailure() throws Exception {
        ScriptedModel model = new ScriptedModel("provider-failure")
            .enqueue(finalTurn("m1", "Done")).enqueueFailure(new IllegalStateException("provider failed"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder()
                        .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty())).build())) {
            var result = new CodeAgentService(runner, model, workspace).run(changeRequest()).runtimeResult();
            assertThat(result.termination()).isIn(RunTermination.MODEL_OUTCOME_UNKNOWN, RunTermination.MODEL_FAILURE);
            assertThat(model.requests()).hasSize(2);
            assertThat(result.terminalFailure()).isPresent();
        }
    }

    private static AgentRequest changeRequest() {
        return new AgentRequest(AgentRequest.text("Make Value.txt contain after.").messages(),
                Map.of(CodeVerificationFinalizationGate.DELIVERY_METADATA, CodeVerificationFinalizationGate.WORKSPACE_CHANGE));
    }

    @Test
    void lostModelResponseAfterAReadReportsTheObservedWorkspaceState() throws Exception {
        Files.writeString(root.resolve("Value.txt"), "before\n");
        ScriptedModel model = new ScriptedModel("lost-response")
            .enqueue(toolTurn("m1", call("read", "read_file", Map.of("path", "Value.txt"))))
            .enqueueFailure(new ModelExecutionException(ModelFailureKind.UNKNOWN, "model.response-lost", "Connection closed"));
        try (CodeWorkspace workspace = workspace(); AgentRunner runner = runner()) {
            CodeRunOutcome outcome = new CodeAgentService(runner, model, workspace).run(changeRequest());
            assertThat(outcome.runtimeResult().termination()).isEqualTo(RunTermination.MODEL_OUTCOME_UNKNOWN);
            assertThat(outcome.status()).isEqualTo(Status.UNKNOWN);
            assertThat(outcome.reasonCode()).isEqualTo("code.operation-outcome-unknown");
            assertThat(outcome.explanation()).contains("model request outcome is unknown", "no file changes",
                    "No workspace command dispatch was recorded");
            assertThat(outcome.execution().complete()).isTrue();
            assertThat(outcome.execution().commandOccurrences()).isEmpty();
            assertThat(Files.readString(root.resolve("Value.txt"))).isEqualTo("before\n");
        }
    }

    @Test
    void anIncompleteFileComparisonDoesNotProveAChangeAfterALostModelResponse() throws Exception {
        try (var oversized = new java.io.RandomAccessFile(root.resolve("large.bin").toFile(), "rw")) {
            oversized.setLength(257L * 1024 * 1024);
        }
        var model = new ScriptedModel("lost-response").enqueueFailure(new ModelExecutionException(
                ModelFailureKind.UNKNOWN, "model.response-lost", "Connection closed"));
        try (CodeWorkspace workspace = workspace(); AgentRunner runner = runner()) {
            CodeRunOutcome outcome = new CodeAgentService(runner, model, workspace).run(changeRequest());
            assertThat(outcome.changes().files()).isEmpty();
            assertThat(outcome.changes().truncated()).isTrue();
            assertThat(outcome.status()).isEqualTo(Status.UNKNOWN);
            assertThat(outcome.reasonCode()).isEqualTo("code.operation-outcome-unknown");
            assertThat(outcome.explanation()).contains("workspace comparison is incomplete")
                .doesNotContain("found no file changes", "after making a workspace change");
        }
    }

    @Test
    void anUnscannedFileInAPreviousDeliveryIsNotReportedAsDeleted() throws Exception {
        Path source = Files.writeString(root.resolve("Value.txt"), "before\n");
        String originalHash = CodeDigests.sha256(Files.readAllBytes(source));
        var editor = new ScriptedModel("editor")
            .enqueue(toolTurn("edit", call("patch", "apply_patch", patch("Value.txt", originalHash, "before", "after"))))
            .enqueue(finalTurn("edited", "Edited."));
        CodeDeliveryRecoveryState recovery;
        try (CodeWorkspace workspace = workspace(); AgentRunner runner = runner()) {
            var service = new CodeAgentService(runner, editor, workspace);
            service.run(changeRequest());
            recovery = service.deliveryRecoveryState().orElseThrow();
        }
        var model = new ScriptedModel("lost-response").enqueueFailure(new ModelExecutionException(
                ModelFailureKind.UNKNOWN, "model.response-lost", "Connection closed"));
        try (CodeWorkspace workspace = workspace(); AgentRunner runner = runner()) {
            var resumed = CodeAgentService.forDeliveryRecovery(runner, model, workspace, recovery);
            try (var oversized = new java.io.RandomAccessFile(root.resolve("000-cache.bin").toFile(), "rw")) {
                oversized.setLength(257L * 1024 * 1024);
                var result = resumed.run(AgentRequest.text("Verify the earlier edit."));
                assertThat(result.changes().truncated()).isTrue();
                assertThat(result.changes().files()).doesNotContainKey("Value.txt");
                assertThat(result.status()).isEqualTo(Status.UNKNOWN);
                assertThat(Files.readString(source)).isEqualTo("after\n");
            }
        }
    }

    @Test
    void verificationFinalizationGivesChangedBuildExactlyOneRecoveryTurn() throws Exception {
        ScriptedModel model = new ScriptedModel("verification-finalization")
            .enqueue(finalTurn("m1", "Implemented"))
            .enqueue(finalTurn("m2", "Implemented, but verification was unavailable"));
        try (CodeWorkspace workspace = workspace()) {
            Files.writeString(root.resolve("Main.java"), "class Main {}\n");
            try (AgentRunner runner = AgentRunners.create(AgentRunnerOptions
                .builder()
                .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
                .build())) {
                CodeRunOutcome outcome =
                        new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Fix the repository"));

                assertThat(model.requests()).hasSize(2);
                assertThat(model.requests().get(1).messages()).anySatisfy(message -> {
                    assertThat(message.metadata())
                        .containsEntry("runtime.input.kind", "finalization-continuation")
                        .containsEntry("finalization.reason-code", CodeVerificationFinalizationGate.REASON_CODE);
                    assertThat(message.requireTextOnly()).contains("no successful host-recognized verification");
                });
                assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
                assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
                assertThat(outcome.runtimeResult().text()).isEqualTo("Implemented, but verification was unavailable");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"检查已完成，后续无需执行命令。",
            "The diagnostic string `no command was run` is documented above.",
            "The old implementation worked without running a command; the current implementation was checked."})
    void finalAnswerWordingDoesNotInventAnotherModelTurn(String summary) throws Exception {
        ScriptedModel model = new ScriptedModel("ordinary-final-summary")
            .enqueue(
                    toolTurn("check",
                            call("check", "run_command",
                                    Map.of("argv",
                                            List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                                    "-version")))))
            .enqueue(finalTurn("final", summary));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions
            .builder()
            .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
            .build())) {
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Inspect the project"));

            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
            assertThat(outcome.runtimeResult().text()).isEqualTo(summary);
            assertThat(model.requests()).hasSize(2);
            assertThat(outcome.verification().required()).isFalse();
        }
    }

    @Test
    void scopedNoMutationWordingCannotRejectAnHonestPartialDelivery() throws Exception {
        Files.writeString(root.resolve("notes.txt"), "before");
        String summary = "已更新文档，未修改文件权限；尚未验证。";
        ScriptedModel model = new ScriptedModel("scoped-mutation-summary")
            .enqueue(
                    toolTurn("edit",
                            call("edit", "apply_patch",
                                    patch("notes.txt", CodeDigests.sha256(Files.readAllBytes(root.resolve("notes.txt"))),
                                            "before", "after"))))
            .enqueue(finalTurn("final", summary));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions
            .builder()
            .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
            .build())) {
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Update the notes"));

            assertThat(model.requests()).hasSize(2);
            assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
            assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
            assertThat(outcome.verification().admitted()).isFalse();
            assertThat(outcome.runtimeResult().text()).isEqualTo(summary);
        }
    }

    @Test
    void confidentProseCannotPromoteUnverifiedChangesToCompleted() throws Exception {
        ScriptedModel model = new ScriptedModel("unsupported-success-claim")
            .enqueue(finalTurn("first", "All tests passed. The changes are verified."))
            .enqueue(finalTurn("second", "All tests passed. The changes are verified."));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions
            .builder()
            .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
            .build())) {
            Files.writeString(root.resolve("Main.java"), "class Main {}\n");
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Fix the project"));

            assertThat(model.requests()).hasSize(2);
            assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
            assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
            assertThat(outcome.verification().admitted()).isFalse();
            assertThat(outcome.verification().relation()).isEqualTo(VerificationRelation.NONE);
        }
    }

    @Test
    void verificationFinalizationDoesNotSpendARecoveryTurnWithoutChanges() throws Exception {
        ScriptedModel model =
                new ScriptedModel("verification-finalization-no-change").enqueue(finalTurn("m1", "No change needed"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions
            .builder()
            .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
            .build())) {
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Inspect the repository"));

            assertThat(model.requests()).hasSize(1);
            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
        }
    }

    @Test
    void verificationFinalizationExplainsThatMavenCompileCannotDeliverJvmSource() throws Exception {
        Files.writeString(root.resolve("Main.java"), "class Main { int value() { return 1; } }\n");
        ScriptedModel model = new ScriptedModel("compile-only-finalization")
            .enqueue(finalTurn("m1", "Implemented"))
            .enqueue(finalTurn("m2", "Implemented, but behavior was not verified"));
        try (CodeWorkspace workspace = workspace()) {
            Files.writeString(root.resolve("Main.java"), "class Main { int value() { return 2; } }\n");
            WorkspaceEvidence.TreeSnapshot current = workspace.productSnapshot().currentTree();
            workspace.evidence().command(Map.of(), current, true, "a".repeat(64), "MAVEN_COMPILE", List.of("."));
            try (AgentRunner runner = AgentRunners.create(AgentRunnerOptions
                .builder()
                .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
                .build())) {
                CodeRunOutcome outcome =
                        new CodeAgentService(runner, model, workspace)
                    .run(AgentRequest.text("Change the return value"));

                assertThat(model.requests()).hasSize(2);
                assertThat(model.requests().get(1).messages())
                    .anySatisfy(message -> assertThat(message.requireTextOnly())
                        .contains("only compiled the changed JVM source", "Maven test-running validation",
                                "without test skips"));
                assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
                assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
            }
        }
    }

    @Test
    void verificationFinalizationAuditsSourceOnlyBehaviorAfterCurrentMavenTests() throws Exception {
        Files.writeString(root.resolve("Main.java"), "class Main { int value() { return 1; } }\n");
        ScriptedModel model = new ScriptedModel("source-only-semantic-audit")
            .enqueue(finalTurn("m1", "Implemented and tested"))
            .enqueue(finalTurn("m2", "Implementation and compatibility audited"));
        try (CodeWorkspace workspace = workspace()) {
            Files.writeString(root.resolve("Main.java"), "class Main { int value() { return 2; } }\n");
            WorkspaceEvidence.TreeSnapshot current = workspace.productSnapshot().currentTree();
            workspace.evidence().command(Map.of(), current, true, "a".repeat(64), "MAVEN", List.of("."));
            try (AgentRunner runner = AgentRunners.create(AgentRunnerOptions
                .builder()
                .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
                .build())) {
                CodeRunOutcome outcome =
                        new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Change behavior"));

                assertThat(model.requests()).hasSize(2);
                assertThat(model.requests().get(1).messages())
                    .anySatisfy(message -> assertThat(message.requireTextOnly())
                        .contains("one adversarial audit of the actual diff", "semantic risk or compatibility case",
                                "public factory and constructor paths", "run_command.stdin"));
                assertThat(outcome.status()).isEqualTo(Status.COMPLETED);
                assertThat(outcome.reasonCode()).isEqualTo("code.completed");
            }
        }
    }

    @Test
    void verificationFinalizationScopesItsRecoveryCountToTheCurrentUserTurn() {
        AgentMessage oldFeedback = AgentMessage
            .builder(MessageId.of("old-feedback"), MessageRole.USER)
            .text("verify")
            .metadata(Map.of("runtime.input.kind", "finalization-continuation", "finalization.reason-code",
                    CodeVerificationFinalizationGate.REASON_CODE))
            .build();
        AgentMessage currentInput = AgentMessage.user(MessageId.of("current-input"), "new task");
        AgentMessage currentFeedback = AgentMessage
            .builder(MessageId.of("current-feedback"), MessageRole.USER)
            .text("verify")
            .metadata(Map.of("runtime.input.kind", "finalization-continuation", "finalization.reason-code",
                    CodeVerificationFinalizationGate.REASON_CODE))
            .build();

        assertThat(CodeVerificationFinalizationGate.alreadyContinued(List.of(oldFeedback, currentInput))).isFalse();
        assertThat(CodeVerificationFinalizationGate.alreadyContinued(List.of(oldFeedback, currentInput,
                AgentMessage.assistant(MessageId.of("candidate"), "done", List.of()), currentFeedback)))
            .isTrue();
    }

    @Test
    void liveRunPreservesRuntimeIdentityEventsControlsAndProductOutcome() throws Exception {
        ScriptedModel model = new ScriptedModel("live-product-run").enqueue(finalTurn("m1", "No workspace change"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeAgentRun live = service.start(AgentRequest.text("Inspect the task"));

            assertThat(live.id().value()).isNotBlank();
            assertThat(live.events()).isNotNull();
            CodeRunOutcome outcome = live.await();
            assertThat(outcome.runtimeResult().runId()).isEqualTo(live.id());
            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
            assertThat(outcome.reasonCode()).isEqualTo("code.answered");
            assertThat(live.state().terminal()).isTrue();
            assertThat(live.outcome().toCompletableFuture().join()).isSameAs(outcome);
            assertThat(model.requests())
                .singleElement()
                .satisfies(request -> assertThat(request.messages())
                    .anySatisfy(message -> assertThat(message.requireTextOnly())
                        .contains("finding existing source files, tests, or documentation does not establish",
                                "run the narrowest", "relevant existing validation")));
        }
    }

    @Test
    void changedButUnverifiedWorkspaceIsOnlyPartial() throws Exception {
        Path source = root.resolve("Verify.java");
        Files.writeString(source, "final class Verify { int value() { return 1; } }\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(source));
        ScriptedModel model = new ScriptedModel("unverified-change")
            .enqueue(toolTurn("m1", call("patch", "apply_patch", patch("Verify.java", hash, "return 1", "return 2"))))
            .enqueue(finalTurn("m2", "Change complete"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeRunOutcome outcome = service.run(AgentRequest.text("Change the return value"));

            assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
            assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
            assertThat(outcome.changes().files()).containsKey("Verify.java");
            assertThat(outcome.verification().relation()).isEqualTo(VerificationRelation.NONE);
        }
    }

    @Test
    void explicitDeliveryRecoveryCarriesPriorChangesIntoCurrentVerification() throws Exception {
        Path source = root.resolve("Recover.java");
        Path classes = Files.createDirectories(root.resolve("target/classes"));
        Files.writeString(source, "final class Recover { int value() { return 1; } }\n");
        String originalHash = CodeDigests.sha256(Files.readAllBytes(source));
        ScriptedModel firstModel = new ScriptedModel("partial-delivery")
            .enqueue(
                    toolTurn("m1",
                            call("patch", "apply_patch", patch("Recover.java", originalHash, "return 1", "return 2"))))
            .enqueue(finalTurn("m2", "Change complete"));

        CodeDeliveryRecoveryState recovery;
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService first = new CodeAgentService(runner, firstModel, workspace);
            CodeRunOutcome partial = first.run(AgentRequest.text("Change the return value"));

            assertThat(partial.reasonCode()).isEqualTo("code.verification-required");
            recovery = first.deliveryRecoveryState().orElseThrow();
            assertThat(recovery.originalFiles()).containsEntry("Recover.java", originalHash);
            assertThat(recovery.originalDisplayTexts())
                .containsEntry("Recover.java", "final class Recover { int value() { return 1; } }\n");
            assertThat(recovery.expectedFiles()).containsEntry("Recover.java",
                    CodeDigests.sha256(Files.readAllBytes(source)));
        }

        List<String> javac = List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "-d",
                classes.toString(), source.toString());
        ScriptedModel recoveryModel = new ScriptedModel("delivery-recovery")
            .enqueue(toolTurn("m3", call("compile", "run_command", Map.of("argv", javac))))
            .enqueue(finalTurn("m4", "Existing change compiled"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService resumed = CodeAgentService.forDeliveryRecovery(runner, recoveryModel, workspace, recovery);

            CodeRunOutcome outcome = resumed.run(AgentRequest.text("Verify the existing partial delivery"));

            assertThat(outcome.status()).isEqualTo(Status.COMPLETED);
            assertThat(outcome.reasonCode()).isEqualTo("code.completed");
            assertThat(outcome.changes().files()).containsExactlyEntriesOf(recovery.expectedFiles());
            assertThat(outcome.verification().admitted()).isTrue();
            assertThat(resumed.workspaceDiff())
                .singleElement()
                .satisfies(diff -> {
                    assertThat(diff.baselineDigest()).isEqualTo(originalHash);
                    assertThat(diff.patchAvailable()).isTrue();
                    CodeArtifactPage page = resumed.readArtifact(diff.patchUri(), 0, Math.toIntExact(diff.patchBytes()));
                    assertThat(new String(page.bytes(), StandardCharsets.UTF_8))
                        .contains("return 1")
                        .contains("return 2");
                });
        }
    }

    @Test
    void deliveryRecoveryRefusesWorkspaceDriftBeforeModelExecution() throws Exception {
        Path source = root.resolve("Drift.java");
        Files.writeString(source, "final class Drift { int value() { return 1; } }\n");
        String originalHash = CodeDigests.sha256(Files.readAllBytes(source));
        ScriptedModel firstModel = new ScriptedModel("partial-before-drift")
            .enqueue(
                    toolTurn("m1",
                            call("patch", "apply_patch", patch("Drift.java", originalHash, "return 1", "return 2"))))
            .enqueue(finalTurn("m2", "Change complete"));
        CodeDeliveryRecoveryState recovery;
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService first = new CodeAgentService(runner, firstModel, workspace);
            first.run(AgentRequest.text("Change the return value"));
            recovery = first.deliveryRecoveryState().orElseThrow();
        }

        Files.writeString(source, "final class Drift { int value() { return 3; } }\n");
        ScriptedModel unused = new ScriptedModel("must-not-run").enqueue(finalTurn("unused", "must not execute"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            assertThatThrownBy(() -> CodeAgentService.forDeliveryRecovery(runner, unused, workspace, recovery))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("workspace drifted");
            assertThat(unused.requests()).isEmpty();
        }
    }

    @Test
    void currentRecognizedValidationAdmitsTheCodingTask() throws Exception {
        Path source = root.resolve("Verify.java");
        Path classes = Files.createDirectories(root.resolve("target/classes"));
        Files.writeString(source, "final class Verify { int value() { return 1; } }\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(source));
        List<String> javac = List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "-d",
                classes.toString(), source.toString());
        ScriptedModel model = new ScriptedModel("verified-change")
            .enqueue(toolTurn("m1", call("patch", "apply_patch", patch("Verify.java", hash, "return 1", "return 2"))))
            .enqueue(toolTurn("m2", call("compile", "run_command", Map.of("argv", javac))))
            .enqueue(finalTurn("m3", "Change compiled"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions
            .builder()
            .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
            .build())) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeRunOutcome outcome = service.run(AgentRequest.text("Change the return value"));

            assertThat(outcome.status()).isEqualTo(Status.COMPLETED);
            assertThat(outcome.reasonCode()).isEqualTo("code.completed");
            assertThat(outcome.verification().relation()).isEqualTo(VerificationRelation.CURRENT);
            assertThat(outcome.verification().kind()).isEqualTo("JAVA_COMPILE");
            assertThat(outcome.verification().admitted()).isTrue();
            assertThat(model.requests()).hasSize(3);
            assertThat(outcome.verification().attempts())
                .singleElement()
                .satisfies(attempt -> {
                    assertThat(attempt.toolCallId()).isEqualTo("compile");
                    assertThat(attempt.command()).contains("javac").contains("Verify.java");
                    assertThat(attempt.commandTruncated()).isFalse();
                    assertThat(attempt.outcome()).isEqualTo(VerificationAttemptOutcome.PASSED);
                    assertThat(attempt.exitCode()).isZero();
                    assertThat(attempt.durationMillis()).isNotNegative();
                    assertThat(attempt.kind()).isEqualTo("JAVA_COMPILE");
                    assertThat(attempt.commandDigest()).hasSize(64);
                    assertThat(attempt.reasonCode()).isEqualTo("VERIFICATION_ACCEPTED");
                    assertThat(attempt.explanation()).contains("javac compiled");
                });
            assertThat(outcome.artifacts())
                .hasSize(3)
                .allSatisfy(artifact -> {
                    if (artifact.stream().equals("diff")) {
                        assertThat(artifact.toolCallId()).isEmpty();
                    } else {
                        assertThat(artifact.toolCallId()).isEqualTo("compile");
                    }
                });
            assertThat(service.workspaceDiff())
                .singleElement()
                .satisfies(diff -> {
                    assertThat(diff.path()).isEqualTo("Verify.java");
                    assertThat(diff.additions()).isEqualTo(1);
                    assertThat(diff.deletions()).isEqualTo(1);
                    assertThat(diff.patchAvailable()).isTrue();
                    CodeArtifactPage page = service.readArtifact(diff.patchUri(), 0, Math.toIntExact(diff.patchBytes()));
                    assertThat(new String(page.bytes(), StandardCharsets.UTF_8))
                        .contains("--- a/Verify.java")
                        .contains("+++ b/Verify.java")
                        .contains("-final class Verify")
                        .contains("+final class Verify");
                });
            assertThat(outcome.execution().commandOccurrences())
                .isNotEmpty()
                .allSatisfy(occurrence -> assertThat(occurrence)
                    .containsEntry("mechanism", "HOST_PROCESS")
                    .containsEntry("boundary", "UNCONFINED"));
        }
    }

    @Test
    void completedButUnreliableValidationRemainsVisibleWithoutAdmittingDelivery() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
        Path source = root.resolve("Verify.java");
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        Files.writeString(source, "final class Verify { int value() { return 1; } }\n");
        Path fakeMaven = root.resolve("mvn");
        Files.writeString(fakeMaven, "#!/bin/sh\nprintf 'tests reported by an unreliable build mode\\n'\n");
        assertThat(fakeMaven.toFile().setExecutable(true)).isTrue();
        String hash = CodeDigests.sha256(Files.readAllBytes(source));
        ScriptedModel model = new ScriptedModel("unreliable-verification-visible")
            .enqueue(toolTurn("m1", call("patch", "apply_patch", patch("Verify.java", hash, "return 1", "return 2"))))
            .enqueue(
                    toolTurn("m2",
                            call("verify", "run_command",
                                    Map.of("argv", List.of(fakeMaven.toString(), "test", "--fail-never")))))
            .enqueue(finalTurn("m3", "Change verified"))
            .enqueue(
                    finalTurn("m4",
                            "The change is applied, but fail-never ignored test failures, so verification is incomplete."));

        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions
            .builder()
            .finalizationGate(new CodeVerificationFinalizationGate(workspace, Optional.empty()))
            .build())) {
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Change the return value"));

            assertThat(model.requests()).hasSize(4);
            assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
            assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
            assertThat(outcome.verification().admitted()).isFalse();
            assertThat(outcome.verification().attempts())
                .singleElement()
                .satisfies(attempt -> {
                    assertThat(attempt.toolCallId()).isEqualTo("verify");
                    assertThat(attempt.command()).contains("mvn", "test", "--fail-never");
                    assertThat(attempt.outcome()).isEqualTo(VerificationAttemptOutcome.NOT_ACCEPTED);
                    assertThat(attempt.exitCode()).isZero();
                    assertThat(attempt.kind()).isEqualTo("MAVEN");
                    assertThat(attempt.reasonCode()).isEqualTo("VALIDATION_FAILURE_IGNORED");
                    assertThat(attempt.explanation()).contains("fail-never", "cannot establish");
                });
        }
    }

    @Test
    void noChangeCheckTaskRetainsItsActualVerificationResult() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
        Files.writeString(root.resolve("pom.xml"), "<project/>\n");
        Path fakeMaven = root.resolve("mvn");
        Files.writeString(fakeMaven, "#!/bin/sh\nprintf 'all checks passed\\n'\n");
        assertThat(fakeMaven.toFile().setExecutable(true)).isTrue();
        ScriptedModel model = new ScriptedModel("no-change-check")
            .enqueue(
                    toolTurn("m1", call("verify", "run_command", Map.of("argv", List.of(fakeMaven.toString(), "test")))))
            .enqueue(finalTurn("m2", "The requested checks passed; no files were changed."));

        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Run the project checks"));

            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
            assertThat(outcome.changes().present()).isFalse();
            assertThat(outcome.verification().required()).isFalse();
            assertThat(outcome.verification().relation()).isEqualTo(VerificationRelation.NONE);
            assertThat(outcome.verification().attempts())
                .singleElement()
                .satisfies(attempt -> {
                    assertThat(attempt.toolCallId()).isEqualTo("verify");
                    assertThat(attempt.outcome()).isEqualTo(VerificationAttemptOutcome.PASSED);
                    assertThat(attempt.exitCode()).isZero();
                    assertThat(attempt.kind()).isEqualTo("MAVEN");
                });
        }
    }

    @Test
    void exposesJavaAuthoritativeWorkspaceDiffBeforeTheRunSettles() throws Exception {
        Path source = root.resolve("Live.java");
        Files.writeString(source, "final class Live { int value = 1; }\n");
        String openingDigest = CodeDigests.sha256(Files.readAllBytes(source));
        CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        CountDownLatch requested = new CountDownLatch(1);
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "live-diff";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request,
                    ModelCallContext context, Consumer<ModelStreamEvent> eventSink) {
                requested.countDown();
                return response;
            }
        };
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);
            CodeAgentRun active = service.start(AgentRequest.text("Change Live.java"));
            assertThat(requested.await(5, TimeUnit.SECONDS)).isTrue();

            Files.writeString(source, "final class Live { int value = 2; }\n");
            CodeAgentService.WorkspaceDiffSnapshot live = service.workspaceDiffSnapshot();

            assertThat(active.state().terminal()).isFalse();
            assertThat(live.changes().files()).containsEntry("Live.java", CodeDigests.sha256(Files.readAllBytes(source)));
            assertThat(live.entries())
                .singleElement()
                .satisfies(diff -> {
                    assertThat(diff.path()).isEqualTo("Live.java");
                    assertThat(diff.baselineDigest()).isEqualTo(openingDigest);
                    assertThat(diff.patchAvailable()).isTrue();
                });
            assertThat(service.workspaceDiffSnapshot()).isSameAs(live);

            response.complete(finalTurn("m1", "Change observed"));
            assertThat(active.outcome().toCompletableFuture().join().changes().files()).isEqualTo(live
                .changes()
                .files());
        }
    }

    @Test
    void workspaceRootVerifyScriptAdmitsAChangedUnknownBuild() throws Exception {
        Path source = root.resolve("Value.txt");
        Files.writeString(source, "before\n");
        Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
        Path verifyScript = root.resolve("verify.sh");
        Files.writeString(verifyScript, "#!/bin/sh\nset -eu\ngrep -q '^after$' Value.txt\n");
        assertThat(verifyScript.toFile().setExecutable(true)).isTrue();
        String hash = CodeDigests.sha256(Files.readAllBytes(source));
        ScriptedModel model = new ScriptedModel("root-verify-script")
            .enqueue(toolTurn("m1", call("patch", "apply_patch", patch("Value.txt", hash, "before", "after"))))
            .enqueue(toolTurn("m2", call("verify", "run_command", Map.of("argv", List.of("./verify.sh")))))
            .enqueue(finalTurn("m3", "Change verified"));

        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace)
                .run(AgentRequest.text("Change the value and run verify.sh"));

            assertThat(outcome.status())
                .as(outcome.reasonCode() + ": " + outcome.explanation() + " / " + outcome.verification())
                .isEqualTo(Status.COMPLETED);
            assertThat(outcome.verification().kind()).isEqualTo("PROJECT_VERIFY_SCRIPT");
            assertThat(outcome.verification().scopePaths()).containsExactly(".");
            assertThat(outcome.verification().admitted()).isTrue();
        }
    }

    @Test
    void commandMutationsAreIncludedInTheActualChangeSet() throws Exception {
        Path source = root.resolve("Generated.java");
        Path classes = Files.createDirectories(root.resolve("target/classes"));
        String javaSource = "final class Generated {}\n";
        List<String> javac = List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "-d",
                classes.toString(), source.toString());
        ScriptedModel model = new ScriptedModel("command-change")
            .enqueue(
                    toolTurn("m1",
                            call("write", "run_command",
                                    Map.of("argv", javaCommand("write-and-return", source.toString(), javaSource)))))
            .enqueue(toolTurn("m2", call("compile", "run_command", Map.of("argv", javac))))
            .enqueue(finalTurn("m3", "Generated source compiled"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeRunOutcome outcome = service.run(AgentRequest.text("Generate the source"));

            assertThat(outcome.status()).isEqualTo(Status.COMPLETED);
            assertThat(outcome.changes().files()).containsEntry("Generated.java",
                    CodeDigests.sha256(Files.readAllBytes(source)));
            assertThat(outcome.verification().scopePaths()).containsExactly("Generated.java");
        }
    }

    @Test
    void aRevertedMutationIsNotReportedAsAProductChange() throws Exception {
        Path file = root.resolve("state.txt");
        Files.writeString(file, "baseline\n");
        ScriptedModel model = new ScriptedModel("reverted-change")
            .enqueue(
                    toolTurn("m1",
                            call("change", "run_command",
                                    Map.of("argv", javaCommand("write-and-return", file.toString(), "temporary\n")))))
            .enqueue(
                    toolTurn("m2",
                            call("revert", "run_command",
                                    Map.of("argv", javaCommand("write-and-return", file.toString(), "baseline\n")))))
            .enqueue(finalTurn("m3", "No remaining change"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeRunOutcome outcome = service.run(AgentRequest.text("Try and revert a change"));

            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
            assertThat(outcome.reasonCode()).isEqualTo("code.answered");
            assertThat(outcome.changes().present()).isFalse();
        }
    }

    @Test
    void validationOfAnUnchangedSourceCannotAdmitChangedCode() throws Exception {
        Path changed = root.resolve("Changed.java");
        Path unrelated = root.resolve("Unrelated.java");
        Files.writeString(changed, "final class Changed { int value() { return 1; } }\n");
        Files.writeString(unrelated, "final class Unrelated {}\n");
        String hash = CodeDigests.sha256(Files.readAllBytes(changed));
        List<String> javac =
                List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), unrelated.toString());
        ScriptedModel model = new ScriptedModel("wrong-validation-scope")
            .enqueue(toolTurn("m1", call("patch", "apply_patch", patch("Changed.java", hash, "return 1", "return 2"))))
            .enqueue(toolTurn("m2", call("compile", "run_command", Map.of("argv", javac))))
            .enqueue(finalTurn("m3", "Change compiled"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeRunOutcome outcome = service.run(AgentRequest.text("Change the return value"));

            assertThat(outcome.status()).isEqualTo(Status.PARTIAL);
            assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
            assertThat(outcome.verification().relation()).isEqualTo(VerificationRelation.CURRENT);
            assertThat(outcome.verification().scopePaths()).containsExactly("Unrelated.java");
            assertThat(outcome.verification().scopeComplete()).isFalse();
            assertThat(outcome.verification().admitted()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownCommandSettlementDominatesTheProductOutcome(boolean check) throws Exception {
        List<String> command = javaCommand("environment");
        if (check) {
            Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
            Path verifier = root.resolve("verify.sh");
            Files.writeString(verifier, "#!/bin/sh\nprintf 'checking\\n'\n");
            assertThat(verifier.toFile().setExecutable(true)).isTrue();
            command = List.of("./verify.sh");
        }
        ScriptedModel model = new ScriptedModel("unknown")
            .enqueue(toolTurn("m1", call("unknown", "run_command", Map.of("argv", command))));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.STDOUT_READ) {
                    throw new IOException("injected capture failure");
                }
            })
            .build();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);

            CodeRunOutcome outcome = service.run(changeRequest());

            assertThat(outcome.status()).isEqualTo(Status.UNKNOWN);
            assertThat(outcome.reasonCode()).isEqualTo("code.operation-outcome-unknown");
            assertThat(outcome.verification().relation()).isEqualTo(VerificationRelation.UNKNOWN);
            Map<String, Object> commandEvidence = workspace.productSnapshot().commands().get(0);
            assertThat(outcome.explanation()).doesNotContain("No workspace command dispatch was recorded");
            assertThat(outcome.execution().commandOccurrences()).singleElement().satisfies(occurrence -> {
                assertThat(occurrence).containsEntry("exitCode", commandEvidence.get("exitCode"))
                        .containsEntry("settlement", commandEvidence.get("settlement"));
                assertThat(occurrence.get("exitCode")).isNotEqualTo(-1);
            });
            if (check) {
                assertThat(outcome.verification().attempts()).singleElement().satisfies(attempt ->
                        assertThat(attempt.outcome()).isEqualTo(VerificationAttemptOutcome.UNKNOWN));
            } else {
                assertThat(outcome.verification().attempts()).isEmpty();
            }
        }
    }

    @Test
    void incompleteCommandRecordsCannotSupplyAnObservedExitCode() throws Exception {
        Map<String, Object> dispatched = Map.of("dispatchStatus", "DISPATCHED", "rootExited", true);
        List<Map<String, Object>> partialRecords = List.of(
                Map.of("settlement", dispatched),
                Map.of("exitCode", -1, "settlement", dispatched),
                Map.of("exitCode", 0, "settlement", Map.of("dispatchStatus", "UNKNOWN", "rootExited", true)),
                Map.of("exitCode", 0, "settlement", Map.of("dispatchStatus", "DISPATCHED", "rootExited", false)),
                Map.of("exitCode", 0, "settlement", Map.of("dispatchStatus", "DISPATCHED")),
                Map.of("exitCode", 0),
                Map.of("exitCode", 2.5, "settlement", dispatched));
        ScriptedModel model = new ScriptedModel("old-evidence").enqueue(finalTurn("m1", "Reviewed."));
        try (CodeWorkspace workspace = workspace(); AgentRunner runner = runner()) {
            for (var partial : partialRecords) {
                var command = new LinkedHashMap<>(partial);
                command.put("execution", Map.of("mechanism", "HOST_PROCESS", "exitCode", 0));
                workspace.evidence().command(command);
            }
            var outcome = new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Inspect history"));
            assertThat(outcome.execution().commandOccurrences()).hasSize(partialRecords.size())
                    .allSatisfy(occurrence -> assertThat(occurrence).doesNotContainKey("exitCode"));
            assertThat(outcome.status()).isEqualTo(Status.UNKNOWN);
            assertThat(outcome.execution().complete()).isFalse();
        }
    }

    @Test
    void preDispatchFailureDoesNotCreateExecutionOccurrenceEvidence() throws Exception {
        ScriptedModel model = new ScriptedModel("pre-dispatch-failure")
            .enqueue(
                    toolTurn("m1",
                            call("missing", "run_command",
                                    Map.of("argv", List.of(root.resolve("missing-executable").toString())))))
            .enqueue(finalTurn("m2", "The requested executable is unavailable"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeRunOutcome outcome =
                    new CodeAgentService(runner, model, workspace)
                .run(AgentRequest.text("Inspect the unavailable command"));

            assertThat(outcome.status()).isEqualTo(Status.ANSWERED);
            assertThat(outcome.execution().commandOccurrences()).isEmpty();
            assertThat(outcome.execution().complete()).isTrue();
            assertThat(workspace.evidenceJson()).contains("NOT_DISPATCHED").doesNotContain("launchStatus");
        }
    }

    @Test
    void serviceCannotReuseCumulativeWorkspaceEvidenceForAnotherTask() throws Exception {
        ScriptedModel model = new ScriptedModel("one-shot").enqueue(finalTurn("m1", "No change"));
        try (CodeWorkspace workspace = workspace();
                AgentRunner runner = runner()) {
            CodeAgentService service = new CodeAgentService(runner, model, workspace);
            service.run(AgentRequest.text("First task"));

            assertThatThrownBy(() -> service.run(AgentRequest.text("Second task")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exactly one");
        }
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLaterFailedVerificationCannotReuseAnEarlierSuccess(boolean rerunSuccessfully) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win"));
        Files.writeString(root.resolve(".gitignore"), "target/\n");
        Path source = root.resolve("Value.txt");
        Files.writeString(source, "before\n");
        Path script = root.resolve("verify.sh");
        Files.writeString(script, "#!/bin/sh\nset -eu\nmkdir -p target\n"
                + "if test -f target/verified-once; then rm target/verified-once; exit 1; fi\n"
                + "grep -q '^after$' Value.txt\ntouch target/verified-once\n");
        assertThat(script.toFile().setExecutable(true)).isTrue();
        String hash = CodeDigests.sha256(Files.readAllBytes(source));
        ScriptedModel model = new ScriptedModel("verification-after-failure")
            .enqueue(toolTurn("m1", call("patch", "apply_patch", patch("Value.txt", hash, "before", "after"))))
            .enqueue(toolTurn("m2", call("passed", "run_command", Map.of("argv", List.of("./verify.sh")))))
            .enqueue(toolTurn("m3", call("failed", "run_command", Map.of("argv", List.of("./verify.sh")))));
        if (rerunSuccessfully) {
            model.enqueue(toolTurn("m4", call("reverified", "run_command", Map.of("argv", List.of("./verify.sh")))));
        }
        model.enqueue(finalTurn("final", "The change is ready"));
        try (CodeWorkspace workspace = workspace(); AgentRunner runner = runner()) {
            CodeRunOutcome outcome = new CodeAgentService(runner, model, workspace)
                .run(AgentRequest.text("Change the value and verify the result"));
            assertThat(outcome.runtimeResult().termination())
                .isEqualTo(io.github.ohyusu.longo.api.runtime.RunTermination.COMPLETED);
            assertThat(outcome.changes().files()).containsOnlyKeys("Value.txt");
            assertThat(outcome.verification().attempts())
                .extracting(CodeRunOutcome.VerificationAttempt::outcome)
                .containsExactlyElementsOf(rerunSuccessfully
                    ? List.of(VerificationAttemptOutcome.PASSED, VerificationAttemptOutcome.FAILED,
                        VerificationAttemptOutcome.PASSED)
                    : List.of(VerificationAttemptOutcome.PASSED, VerificationAttemptOutcome.FAILED));
            assertThat(outcome.status()).isEqualTo(rerunSuccessfully ? Status.COMPLETED : Status.PARTIAL);
            assertThat(outcome.verification().admitted()).isEqualTo(rerunSuccessfully);
        }
    }

    private CodeWorkspace workspace() throws Exception {
        return CodeWorkspace.builder(root).artifactDirectory(root.resolve(".artifacts")).build();
    }

    private static AgentRunner runner() {
        return AgentRunners.create(AgentRunnerOptions.builder().build());
    }

    private static ToolCall call(String id, String tool, Map<String, ?> arguments) {
        return new ToolCall(ToolCallId.of(id), tool, CodeJson.write(arguments));
    }

    private static ModelResponse toolTurn(String id, ToolCall call) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), "", List.of(call)));
    }

    private static ModelResponse finalTurn(String id, String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), text, List.of()));
    }

    private static Map<String, Object> patch(String path, String hash, String oldText, String newText) {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("path", path);
        file.put("expectedSha256", hash);
        file.put("replacements", List.of(Map.of("oldText", oldText, "newText", newText)));
        return Map.of("files", List.of(file));
    }

    private static List<String> javaCommand(String... arguments) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(CodeWorkspaceTest.CommandFixture.class.getName());
        command.addAll(List.of(arguments));
        return command;
    }
}
