package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.appserver.session.CodeTaskOutcome;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductParallelWorktreeTest {
    @TempDir
    Path temporary;

    @Test
    void parallelWorktreesKeepApprovalsFilesAndEvidenceIndependentWhileLocalWorkspaceIsLeased() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("repository"));
        String original = "final class Main { static int value() { return 1; } }\n";
        Files.writeString(workspace.resolve("Main.java"), original);
        git(workspace, "init");
        git(workspace, "config", "user.email", "compileflow@example.test");
        git(workspace, "config", "user.name", "CompileFlow Test");
        git(workspace, "add", "Main.java");
        git(workspace, "commit", "-m", "initial");
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_"
                        + "PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY",
                        "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", temporary.resolve("sessions").toString(),
                        "LONGO_PRODUCT_STATE_FILE", temporary.resolve("ui.json").toString()), workspace);
        AtomicInteger modelsOpened = new AtomicInteger();
        LongoCodeProductHost host = new LongoCodeProductHost(configuration, selected -> {
            int value = modelsOpened.incrementAndGet();
            return selected.workspace().equals(workspace.toAbsolutePath().normalize())
                    ? new ScriptedModel("local-lease")
                    : editingModel(original, value);
        });
        assertThat(host.capabilities()).contains(CodeProductCapability.PARALLEL_RUNS);
        SessionId firstId = SessionId.of("parallel-first");
        SessionId secondId = SessionId.of("parallel-second");
        Path firstWorkspace = Path.of(host.createManagedWorktree(firstId).orElseThrow().workspacePath());
        Path secondWorkspace = Path.of(host.createManagedWorktree(secondId).orElseThrow().workspacePath());
        CountDownLatch firstApproval = new CountDownLatch(1);
        CountDownLatch secondApproval = new CountDownLatch(1);
        CompletableFuture<ApprovalDecision> firstDecision = new CompletableFuture<>();
        CompletableFuture<ApprovalDecision> secondDecision = new CompletableFuture<>();

        try (CodeTask local = host.open(CodeTaskRequest.normal(request -> approved()));
                CodeTask first = host.open(CodeTaskRequest.normal(request -> {
            if (!request.call().toolName().equals("apply_patch")) {
                return approved();
            }
            firstApproval.countDown();
            return firstDecision;
        }, firstId));
                CodeTask second = host.open(CodeTaskRequest.normal(request -> {
            if (!request.call().toolName().equals("apply_patch")) {
                return approved();
            }
            secondApproval.countDown();
            return secondDecision;
        }, secondId))) {
            assertThat(local).isNotNull();
            assertThat(modelsOpened).hasValue(3);
            assertThatThrownBy(() -> host.open(CodeTaskRequest.normal(request -> approved())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Another Longo task is active");
            assertThat(modelsOpened).hasValue(3);

            CodeAgentRun firstRun = first.start(AgentRequest.text("Change the value in the first isolated task"));
            CodeAgentRun secondRun = second.start(AgentRequest.text("Change the value in the second isolated task"));
            assertThat(firstApproval.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(secondApproval.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(firstRun.id()).isNotEqualTo(secondRun.id());
            assertThat(Files.readString(firstWorkspace.resolve("Main.java"))).isEqualTo(original);
            assertThat(Files.readString(secondWorkspace.resolve("Main.java"))).isEqualTo(original);

            firstDecision.complete(approved().join());
            CodeRunOutcome firstOutcome = firstRun.outcome().toCompletableFuture().get(20, TimeUnit.SECONDS);
            assertThat(firstOutcome.runtimeResult().termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(firstOutcome.status()).isEqualTo(CodeRunOutcome.Status.COMPLETED);
            assertThat(secondRun.outcome().toCompletableFuture()).isNotDone();
            assertThat(Files.readString(firstWorkspace.resolve("Main.java"))).contains("return 2");
            assertThat(Files.readString(secondWorkspace.resolve("Main.java"))).isEqualTo(original);

            secondDecision.complete(approved().join());
            CodeRunOutcome secondOutcome = secondRun.outcome().toCompletableFuture().get(20, TimeUnit.SECONDS);
            assertThat(secondOutcome.status()).isEqualTo(CodeRunOutcome.Status.COMPLETED);
            assertThat(Files.readString(secondWorkspace.resolve("Main.java"))).contains("return 3");
            assertThat(Files.readString(workspace.resolve("Main.java"))).isEqualTo(original);
            assertThat(first.service().workspaceDiff())
                .hasSize(1)
                .allSatisfy(entry -> assertThat(entry.path()).isEqualTo("Main.java"));
            assertThat(second.service().workspaceDiff())
                .hasSize(1)
                .allSatisfy(entry -> assertThat(entry.path()).isEqualTo("Main.java"));
        }

        assertThat(host.sessions(10))
            .hasSize(2)
            .allSatisfy(session -> assertThat(session.taskOutcome())
                .isEqualTo(CodeTaskOutcome.CHANGES_READY));
        assertThat(host.deleteSession(firstId).deleted()).isTrue();
        assertThat(firstWorkspace).doesNotExist();
        assertThat(Files.readString(secondWorkspace.resolve("Main.java"))).contains("return 3");
        assertThat(Files.readString(workspace.resolve("Main.java"))).isEqualTo(original);
        assertThat(host.deleteSession(secondId).deleted()).isTrue();
    }

    private static ScriptedModel editingModel(String original, int value) {
        try {
            JsonMapper json = JsonMapper.builder().build();
            String digest = HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(original.getBytes(StandardCharsets.UTF_8)));
            String patch = json.writeValueAsString(Map.of("files",
                    List.of(Map.of("path", "Main.java", "expectedSha256", digest, "replacements",
                            List.of(Map.of("oldText", "return 1", "newText", "return " + value))))));
            String command = json.writeValueAsString(Map.of("argv",
                    List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "-d", "target/classes",
                            "Main.java")));
            return new ScriptedModel("parallel-" + value)
                .enqueue(toolTurn("edit", "apply_patch", patch))
                .enqueue(toolTurn("verify", "run_command", command))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("final"), "Change verified",
                        List.of())));
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static ModelResponse toolTurn(String id, String tool, String arguments) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), "",
                List.of(new ToolCall(ToolCallId.of(id + "-call"), tool, arguments))));
    }

    private static CompletableFuture<ApprovalDecision> approved() {
        return CompletableFuture.completedFuture(
                new ApprovalDecision(ApprovalDecision.Outcome.APPROVED, "test", "Approve exact isolated effect",
                        Instant.now()));
    }

    private static void git(Path workspace, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).as(output).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
    }
}
