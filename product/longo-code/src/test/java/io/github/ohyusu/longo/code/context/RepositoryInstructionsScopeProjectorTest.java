package io.github.ohyusu.longo.code.context;

import static org.assertj.core.api.Assertions.assertThat;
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
import io.github.ohyusu.longo.code.workspace.CodeEditingProtocol;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RepositoryInstructionsScopeProjectorTest {
    @TempDir
    Path root;

    @Test
    void injectsOnlyApplicableNestedChainAfterACompletedPathTool() throws Exception {
        Files.writeString(root.resolve("AGENTS.md"), "root-guidance\n");
        Files.createDirectories(root.resolve("src/deep"));
        Files.createDirectories(root.resolve("lib"));
        Files.writeString(root.resolve("src/AGENTS.md"), "source-guidance\n");
        Files.writeString(root.resolve("src/deep/AGENTS.override.md"), "deep-guidance\n");
        Files.writeString(root.resolve("lib/AGENTS.md"), "library-guidance\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            RepositoryInstructionsScopeProjector projector =
                    (RepositoryInstructionsScopeProjector) workspace.repositoryInstructionsContextProjector();
            ToolCall call = new ToolCall(ToolCallId.of("read-1"), "read_file", pathInput("src/deep/App.java"));
            List<AgentMessage> projected = project(projector, completed(call));
            List<AgentMessage> contexts =
                    projected
                .stream()
                .filter(message -> message.role() == MessageRole.CONTEXT)
                .toList();

            assertThat(contexts)
                .extracting(message -> message.metadata().get("path"))
                .containsExactly("src/AGENTS.md", "src/deep/AGENTS.override.md");
            assertThat(contexts)
                .extracting(AgentMessage::requireTextOnly)
                .allSatisfy(content -> assertThat(content).doesNotContain("root-guidance", "library-guidance"));
        }
    }

    @Test
    void ignoresUnexecutedAndOutsideWorkspaceToolPaths() throws Exception {
        Files.createDirectories(root.resolve("module"));
        Files.writeString(root.resolve("module/AGENTS.md"), "module-guidance\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            RepositoryInstructionsScopeProjector projector =
                    (RepositoryInstructionsScopeProjector) workspace.repositoryInstructionsContextProjector();
            ToolCall pending = new ToolCall(ToolCallId.of("pending"), "read_file", pathInput("module/App.java"));
            assertThat(
                    project(projector,
                            List.of(AgentMessage.assistant(MessageId.of("assistant-pending"), "", List.of(pending)))))
                .noneMatch(message -> message.role() == MessageRole.CONTEXT);

            ToolCall outside = new ToolCall(ToolCallId.of("outside"), "read_file", pathInput("../outside.txt"));
            assertThat(project(projector, completed(outside))).noneMatch(message -> message.role() == MessageRole.CONTEXT);
        }
    }

    @Test
    void appliesNestedInstructionsToBothStructuredWriteTools() throws Exception {
        Files.createDirectories(root.resolve("game"));
        Files.writeString(root.resolve("game/AGENTS.md"), "game-guidance\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            RepositoryInstructionsScopeProjector projector =
                    (RepositoryInstructionsScopeProjector) workspace.repositoryInstructionsContextProjector();
            ToolCall write = new ToolCall(ToolCallId.of("write-1"), "write_file",
                    "{\"path\":\"game/app.js\",\"expectedSha256\":\"absent\",\"content\":\"\"}");
            ToolCall patch = new ToolCall(ToolCallId.of("patch-1"), "apply_patch",
                    "{\"files\":[{\"path\":\"game/app.js\",\"expectedSha256\":\"absent\","
                    + "\"operation\":\"create\",\"content\":\"\"}]}");

            assertThat(project(projector, completed(write)))
                .filteredOn(message -> message.role() == MessageRole.CONTEXT)
                .extracting(message -> message.metadata().get("path"))
                .containsExactly("game/AGENTS.md");
            assertThat(project(projector, completed(patch)))
                .filteredOn(message -> message.role() == MessageRole.CONTEXT)
                .extracting(message -> message.metadata().get("path"))
                .containsExactly("game/AGENTS.md");
        }
    }

    @Test
    void appliesNestedInstructionsAfterCanonicalFreeFormPatch() throws Exception {
        Files.createDirectories(root.resolve("game"));
        Files.createDirectories(root.resolve("library"));
        Files.writeString(root.resolve("game/AGENTS.md"), "game-guidance\n");
        Files.writeString(root.resolve("library/AGENTS.md"), "library-guidance\n");

        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            Tool patch = workspace.tools()
                .stream()
                .filter(candidate -> candidate.spec().name().equals("apply_patch"))
                .findFirst()
                .orElseThrow();
            ToolCall call = ToolCall.freeForm(ToolCallId.of("canonical-patch"), "apply_patch",
                    """
                    *** Begin Patch
                    *** Add File: game/app.js
                    +export const ready = true;
                    *** End Patch
                    """, Map.of());
            ToolInvocation invocation = new ToolInvocation(RunId.of("scope-test-run"),
                    TurnId.of("scope-test-turn"), call.id(), call.toolName(), call.input(), Map.of());
            ToolResult result = patch.handler()
                .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture()
                .join();
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(root.resolve("game/app.js"))).isEqualTo("export const ready = true;\n");

            List<AgentMessage> completed = List.of(
                    AgentMessage.assistant(MessageId.of("assistant-canonical-patch"), "", List.of(call)),
                    AgentMessage.tool(MessageId.of("result-canonical-patch"), call.id(), result.payload(),
                            ToolResultFact.from(call.toolName(), result), result.metadata()));
            RepositoryInstructionsScopeProjector projector =
                    (RepositoryInstructionsScopeProjector) workspace.repositoryInstructionsContextProjector();
            assertThat(project(projector, completed))
                .filteredOn(message -> message.role() == MessageRole.CONTEXT)
                .extracting(message -> message.metadata().get("path"))
                .containsExactly("game/AGENTS.md");
        }
    }

    private static List<AgentMessage> completed(ToolCall call) {
        ToolResult success = ToolResult.success("ok");
        return List.of(AgentMessage.assistant(MessageId.of("assistant-" + call.id().value()), "", List.of(call)),
                AgentMessage.tool(MessageId.of("result-" + call.id().value()), call.id(), "ok",
                        ToolResultFact.from(call.toolName(), success), Map.of()));
    }

    private static String pathInput(String path) {
        return "{\"path\":\"" + path + "\"}";
    }

    private static List<AgentMessage> project(RepositoryInstructionsScopeProjector projector,
            List<AgentMessage> messages) {
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("scope-test-agent"), RunId.of("scope-test-run"), TurnId.of("scope-test-turn"),
                    Instant.now().plusSeconds(30))
            .conversation(messages)
            .build();
        return projector.project(messages, context).toCompletableFuture().join();
    }
}
