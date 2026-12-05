package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class WorkspaceVerificationPathIdentityTest {
    private static final String ORIGINAL = "class Subject { static int value() { return 1; } }\n";
    private static final String LITERAL = "dir\\Actual.java";
    private static final String NESTED = "dir/Actual.java";
    @TempDir Path temporary;

    @BeforeEach
    void requireLiteralBackslashFilesystem() {
        assumeTrue(FileSystems.getDefault().getSeparator().equals("/"));
    }

    @Test
    void compilingALiteralBackslashNeighborCannotCertifyTheModifiedNestedFile() throws Exception {
        Fixture fixture = fixture();
        Report report = run(fixture, NESTED, "return \"not-an-int\";", LITERAL);

        assertRealCompilation(fixture, report);
        assertThat(Files.readString(fixture.root().resolve(NESTED))).contains("return \"not-an-int\";");
        assertThat(Files.readString(fixture.root().resolve(LITERAL))).isEqualTo(ORIGINAL);
        assertThat(report.outcome().changes().files()).containsOnlyKeys(NESTED);
        assertThat(report.outcome().status()).isEqualTo(CodeRunOutcome.Status.PARTIAL);
        assertThat(report.outcome().verification().scopePaths()).containsExactly(LITERAL);
        assertThat(report.outcome().verification().scopeComplete()).isFalse();
    }

    @Test
    void anUnchangedLiteralBackslashSourceRetainsItsExactVerificationScope() throws Exception {
        Fixture fixture = fixture();
        String javac = Path.of(System.getProperty("java.home"), "bin", "javac").toString();
        try (CodeWorkspace workspace = CodeWorkspace.builder(fixture.root())
                .artifactDirectory(fixture.artifacts()).build()) {
            Tool command = workspace.tools().stream().filter(tool -> tool.spec().name().equals("run_command"))
                    .findFirst().orElseThrow();
            ToolResult result = command.handler().execute(new ToolInvocation(RunId.of("scope-run"),
                    TurnId.of("scope-turn"), ToolCallId.of("compile"), command.spec().name(),
                    ToolInput.json(CodeJson.write(Map.of("argv",
                            List.of(javac, "-d", fixture.classes().toString(), LITERAL)))), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(20), () -> false))
                    .toCompletableFuture().join();
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(fixture.classes().resolve("Subject.class")).isRegularFile();
            var snapshot = workspace.productSnapshot();
            assertThat(snapshot.changedFiles()).isEmpty();
            assertThat(snapshot.verificationRelation()).isEqualTo("CURRENT");
            assertThat(snapshot.verifiedScopePaths()).containsExactly(LITERAL);
        }
    }

    @Test
    void ordinaryCompilationStillCertifiesItsOwnModifiedSource() throws Exception {
        Fixture fixture = fixture();
        Report report = run(fixture, NESTED, "return 2;", NESTED);

        assertRealCompilation(fixture, report);
        assertThat(Files.readString(fixture.root().resolve(LITERAL))).isEqualTo(ORIGINAL);
        assertThat(report.outcome().changes().files()).containsOnlyKeys(NESTED);
        assertThat(report.outcome().status()).isEqualTo(CodeRunOutcome.Status.COMPLETED);
        assertThat(report.outcome().verification().scopePaths()).containsExactly(NESTED);
        assertThat(report.outcome().verification().scopeComplete()).isTrue();
    }

    @Test
    void anOrdinaryUnrelatedSourceCannotCertifyTheModifiedFile() throws Exception {
        Fixture fixture = fixture();
        Files.createDirectories(fixture.root().resolve("other"));
        Files.writeString(fixture.root().resolve("other/Actual.java"), ORIGINAL);
        Report report = run(fixture, NESTED, "return \"not-an-int\";", "other/Actual.java");

        assertRealCompilation(fixture, report);
        assertThat(Files.readString(fixture.root().resolve(NESTED))).contains("return \"not-an-int\";");
        assertThat(report.outcome().changes().files()).containsOnlyKeys(NESTED);
        assertThat(report.outcome().status()).isEqualTo(CodeRunOutcome.Status.PARTIAL);
        assertThat(report.outcome().verification().scopePaths()).containsExactly("other/Actual.java");
        assertThat(report.outcome().verification().scopeComplete()).isFalse();
    }

    private Fixture fixture() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.createDirectory(root.resolve("dir"));
        Files.writeString(root.resolve(NESTED), ORIGINAL);
        Files.writeString(root.resolve(LITERAL), ORIGINAL);
        assertThat(Files.isSameFile(root.resolve(NESTED), root.resolve(LITERAL))).isFalse();
        return new Fixture(root, Files.createDirectory(temporary.resolve("classes")),
                temporary.resolve("artifacts"));
    }

    private static Report run(Fixture fixture, String changed, String replacement, String compiled) throws Exception {
        String javac = Path.of(System.getProperty("java.home"), "bin", "javac").toString();
        ScriptedModel model = new ScriptedModel("verification-path")
                .enqueue(tool("edit", "edit_file",
                        Map.of("path", changed, "oldText", "return 1;", "newText", replacement)))
                .enqueue(tool("compile", "run_command",
                        Map.of("argv", List.of(javac, "-d", fixture.classes().toString(), compiled))))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("final-message"),
                        "The requested edit is ready for review.", List.of())));
        try (CodeWorkspace workspace = CodeWorkspace.builder(fixture.root())
                .artifactDirectory(fixture.artifacts()).build();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder().build())) {
            CodeRunOutcome outcome = new CodeAgentService(runner, model, workspace)
                    .run(AgentRequest.text("Apply the requested edit and compile the specified source"));
            return new Report(outcome, workspace.productSnapshot());
        }
    }

    private static void assertRealCompilation(Fixture fixture, Report report) {
        assertThat(fixture.classes().resolve("Subject.class")).isRegularFile();
        assertThat(report.snapshot().commands()).hasSize(1);
        assertThat(((Number) report.snapshot().commands().get(0).get("exitCode")).intValue()).isZero();
        assertThat(((Map<?, ?>) report.snapshot().commands().get(0).get("verification")).get("accepted")).isEqualTo(true);
        assertThat(report.outcome().verification().relation()).isEqualTo(CodeRunOutcome.VerificationRelation.CURRENT);
        assertThat(report.outcome().verification().evidenceComplete()).isTrue();
    }

    private static ModelResponse tool(String id, String name, Map<String, ?> input) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id + "-message"), "",
                List.of(new ToolCall(ToolCallId.of(id), name, CodeJson.write(input)))));
    }

    private record Fixture(Path root, Path classes, Path artifacts) {}
    private record Report(CodeRunOutcome outcome, WorkspaceEvidence.ProductSnapshot snapshot) {}
}
