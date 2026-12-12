package io.github.ohyusu.longo.code.workspace;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitDiffVerificationScopeTest {
    @TempDir Path temporary;

    @Test
    void aCleanNestedRepositoryCannotCertifyChangesInItsParent() throws Exception {
        Path workspace = repository(false);
        git(workspace.resolve("child"), "init", "-q");
        try (var code = open(workspace)) {
            Files.writeString(workspace.resolve("a.md"), "trailing whitespace   \n");
            assertEquals(2, runGit(workspace, "diff", "--check"));
            var snapshot = successfulCheck(code);
            assertEquals("NONE", snapshot.verificationRelation());
            assertTrue(snapshot.verifiedScopePaths().isEmpty());
        }
    }

    @Test
    void childInTheSameRepositoryCanCheckTheEntireWorkspace() throws Exception {
        Path workspace = repository(true);
        try (var code = open(workspace)) {
            Files.writeString(workspace.resolve("a.md"), "valid\n");
            var snapshot = successfulCheck(code);
            assertEquals("CURRENT", snapshot.verificationRelation());
            assertEquals(List.of("a.md"), snapshot.verifiedScopePaths());
        }
    }

    @Test
    void relativeGitDiffCoversOnlyTheCommandSubtreeWithWorkspaceRelativeNames() throws Exception {
        Path workspace = repository(true);
        git(workspace, "config", "diff.relative", "true");
        try (var code = open(workspace)) {
            Files.writeString(workspace.resolve("a.md"), "trailing whitespace   \n");
            Files.writeString(workspace.resolve("child/a.md"), "valid\n");
            var snapshot = successfulCheck(code);
            assertEquals(List.of("child/a.md"), snapshot.verifiedScopePaths());
        }
    }

    private Path repository(boolean subdirectory) throws Exception {
        Path repo = Files.createDirectory(temporary.resolve("project"));
        Path workspace = subdirectory ? Files.createDirectory(repo.resolve("module")) : repo;
        Path child = Files.createDirectory(workspace.resolve("child"));
        Files.writeString(workspace.resolve("a.md"), "before\n");
        Files.writeString(child.resolve("a.md"), "before\n");
        git(repo, "init", "-q");
        git(repo, "add", ".");
        git(repo, "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-qm", "baseline");
        return workspace;
    }

    private CodeWorkspace open(Path workspace) throws Exception {
        return CodeWorkspace.builder(workspace).artifactDirectory(temporary.resolve("artifacts")).build();
    }

    private static WorkspaceEvidence.ProductSnapshot successfulCheck(CodeWorkspace code) throws Exception {
        var tool = code.tools().stream().filter(value -> value.spec().name().equals("run_command")).findFirst().orElseThrow();
        var input = ToolInput.json(CodeJson.write(Map.of("argv", List.of("git", "diff", "--check"), "cwd", "child")));
        var result = tool.handler().execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"),
                ToolCallId.of("check"), tool.spec().name(), input, Map.of()),
                new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture().get(35, TimeUnit.SECONDS);
        assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome(), result.requireTextOnly());
        assertEquals(0, CodeJson.object(result.structuredJson().orElseThrow()).get("exitCode").intValue());
        return code.productSnapshot();
    }

    private static void git(Path cwd, String... args) throws Exception {
        assertEquals(0, runGit(cwd, args));
    }

    private static int runGit(Path cwd, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", cwd.toString()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        GitProcessBoundary.isolate(builder);
        var process = builder.start();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        return process.exitValue();
    }
}
