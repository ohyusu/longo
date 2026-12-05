package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorkspacePortableChangeEvidenceTest {
    @TempDir Path temporary;

    @BeforeEach
    void requiresLiteralBackslashFileNames() {
        assumeTrue(temporary.getFileSystem().getSeparator().equals("/"));
    }

    @Test
    void createRejectsNonPortablePathBeforeCreatingParentsOrFiles() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        try (CodeWorkspace workspace = open(root)) {
            String path = "new\\parent/file.txt";
            ToolResult result = call(workspace, "write_file",
                    Map.of("path", path, "expectedSha256", "absent", "content", "new\n"));
            assertAll(
                    () -> assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome()),
                    () -> assertFalse(Files.exists(root.resolve("new\\parent"))),
                    () -> assertTrue(workspace.productSnapshot().changedFiles().isEmpty()),
                    () -> assertFalse(workspace.productSnapshot().changedFilesTruncated()));
        }
    }

    @Test
    void existingNonPortableFileRemainsReadableButCannotBeMutated() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        String path = "existing\\file.txt";
        Files.writeString(root.resolve(path), "before\n");
        try (CodeWorkspace workspace = open(root)) {
            assertEquals(ToolResult.Outcome.SUCCEEDED, call(workspace, "read_file", Map.of("path", path)).outcome());
            ToolResult edited = call(workspace, "edit_file", Map.of("path", path, "oldText", "before", "newText", "after"));
            assertAll(
                    () -> assertEquals(ToolResult.Outcome.KNOWN_FAILURE, edited.outcome()),
                    () -> assertEquals("before\n", Files.readString(root.resolve(path))),
                    () -> assertTrue(workspace.productSnapshot().changedFiles().isEmpty()));
        }
    }

    @Test
    void mutationAdmissionUsesTheCanonicalRelativePath() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        try (CodeWorkspace workspace = open(root)) {
            ToolResult result = call(workspace, "write_file", Map.of("path", "unused\\segment/../safe.txt",
                    "expectedSha256", "absent", "content", "safe\n"));
            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome());
            assertEquals("safe\n", Files.readString(root.resolve("safe.txt")));
            var snapshot = workspace.productSnapshot();
            assertEquals(List.of("safe.txt"), snapshot.changedFiles().keySet().stream().toList());
            assertFalse(snapshot.changedFilesTruncated());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE", "UPDATE", "DELETE"})
    void externalNonPortableChangesRemainPartialWithoutBreakingDiffProjection(String operation) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        String path = "external\\file.txt";
        if (!operation.equals("CREATE")) Files.writeString(root.resolve(path), "before\n");
        try (CodeWorkspace workspace = open(root)) {
            if (operation.equals("DELETE")) Files.delete(root.resolve(path));
            else Files.writeString(root.resolve(path), "after\n");
            Files.writeString(root.resolve("good.txt"), "portable\n");
            var snapshot = workspace.productSnapshot();
            var changes = new CodeRunOutcome.ChangeSet(snapshot.changedFiles(), snapshot.changedFilesTruncated());
            assertAll(
                    () -> assertTrue(snapshot.changedFilesTruncated(), "The exported change set must disclose the omitted path"),
                    () -> assertFalse(snapshot.changedFiles().containsKey(path)),
                    () -> assertTrue(changes.present()),
                    () -> assertEquals(!operation.equals("DELETE"), snapshot.currentTree().fileDigests().containsKey(path),
                            "The original tree observation retains the actual native file identity"),
                    () -> assertEquals(List.of("good.txt"), workspace.workspaceDiff(changes,
                            workspace.openingFileStates(changes.files().keySet()), "portable-run")
                            .stream().map(CodeWorkspaceDiffEntry::path).toList()));
        }
    }

    private CodeWorkspace open(Path root) throws Exception {
        return CodeWorkspace.builder(root).artifactDirectory(temporary.resolve("artifacts")).build();
    }

    private static ToolResult call(CodeWorkspace workspace, String name, Map<String, ?> input) {
        Tool tool = workspace.tools().stream().filter(value -> value.spec().name().equals(name)).findFirst().orElseThrow();
        var invocation = new ToolInvocation(RunId.of("portable-run"), TurnId.of("turn"),
                ToolCallId.of("call"), name, ToolInput.json(CodeJson.write(input)), Map.of());
        return tool.handler().execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture().join();
    }
}
