package io.github.ohyusu.longo.code.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class RepositoryInstructionPathIdentityTest {
    @TempDir
    Path temporary;

    @Test
    void ordinaryDirectoryRetainsItsInstructionScope() throws Exception {
        assertInstructionScope("module", false);
    }

    @Test
    void controlCharacterDirectoryRetainsItsInstructionScope() throws Exception {
        assumeTrue(File.separatorChar == '/');
        assertInstructionScope("line\nbreak", false);
    }

    @Test
    void literalBackslashDirectoryDoesNotBorrowNestedDirectoryInstructions() throws Exception {
        assumeTrue(File.separatorChar == '/');
        assertInstructionScope("slash\\name", true);
    }

    @Test
    void distinctRealPathsHaveDistinctSnapshotIdentities() throws Exception {
        assumeTrue(File.separatorChar == '/');
        Path control = Files.createDirectories(temporary.resolve("control").resolve("line\nbreak"));
        Path literal = Files.createDirectories(temporary.resolve("literal").resolve("line" + '\\' + "u000abreak"));
        Files.writeString(control.resolve("AGENTS.md"), "same-guidance\n");
        Files.writeString(literal.resolve("AGENTS.md"), "same-guidance\n");

        var first = RepositoryInstructionsContextContributor.capture(
                io.github.ohyusu.longo.code.workspace.WorkspacePaths.open(control.getParent()),
                temporary.resolve("control-artifacts"));
        var second = RepositoryInstructionsContextContributor.capture(
                io.github.ohyusu.longo.code.workspace.WorkspacePaths.open(literal.getParent()),
                temporary.resolve("literal-artifacts"));

        assertThat(first.identity()).isNotEqualTo(second.identity());
    }

    private void assertInstructionScope(String directory, boolean withDecoy) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path actual = Files.createDirectory(root.resolve(directory));
        Files.writeString(actual.resolve("AGENTS.md"), "actual-directory-guidance\n");
        Files.writeString(actual.resolve("note.txt"), "actual-workspace-content\n");
        if (withDecoy) {
            Path decoy = Files.createDirectories(root.resolve("slash/name"));
            Files.writeString(decoy.resolve("AGENTS.md"), "unrelated-nested-guidance\n");
        }

        try (CodeWorkspace workspace = CodeWorkspace.builder(root)
                .artifactDirectory(temporary.resolve("artifacts"))
                .build()) {
            Tool read = workspace.tools().stream()
                    .filter(tool -> tool.spec().name().equals("read_file"))
                    .findFirst().orElseThrow();
            String input = JsonMapper.builder().build()
                    .writeValueAsString(Map.of("path", directory + "/note.txt"));
            ToolCall call = new ToolCall(ToolCallId.of("path-read"), "read_file", input);
            RunId runId = RunId.of("path-scope-run");
            TurnId turnId = TurnId.of("path-scope-turn");
            ToolInvocation invocation = new ToolInvocation(runId, turnId, call.id(),
                    call.toolName(), call.input(), Map.of());
            ToolResult result = read.handler().execute(invocation,
                    new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                    .toCompletableFuture().join();
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(result.payload().requireTextOnly()).contains("actual-workspace-content");

            List<AgentMessage> messages = List.of(
                    AgentMessage.assistant(MessageId.of("path-assistant"), "", List.of(call)),
                    AgentMessage.tool(MessageId.of("path-result"), call.id(), result.payload(),
                            ToolResultFact.from(call.toolName(), result), result.metadata()));
            HarnessStepContext context = HarnessStepContext.builder(AgentId.of("path-agent"),
                    runId, turnId, Instant.now().plusSeconds(30))
                    .conversation(messages).build();
            List<AgentMessage> projected = workspace.repositoryInstructionsContextProjector()
                    .project(messages, context).toCompletableFuture().join();
            List<String> instructions = projected.stream()
                    .filter(message -> message.role() == MessageRole.CONTEXT)
                    .map(AgentMessage::requireTextOnly).toList();

            assertThat(instructions).describedAs("instructions for the exact successfully read directory")
                    .anySatisfy(text -> assertThat(text).contains("actual-directory-guidance"));
            assertThat(instructions).allSatisfy(text ->
                    assertThat(text).doesNotContain("unrelated-nested-guidance"));
        }
    }
}
