package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspacePatchPermissionsTest {
    private static final Set<PosixFilePermission> ORIGINAL = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final Set<PosixFilePermission> USER_CHANGED = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"committed-failure", "uncommitted-before-write", "completed-drift", "created-failure"})
    void livePatchPreservesForeignPermissionChangesAndItsUnresolvedImages(String scenario) throws Exception {
        boolean created = scenario.equals("created-failure");
        Path root = fixture(created);
        Path changed = root.resolve(scenario.equals("uncommitted-before-write") ? "second.txt" : "first.txt");
        Map<String, Object> first = created
                ? Map.of("path", "first.txt", "operation", "create", "expectedSha256", "absent", "content", "first after\n")
                : update(root, "first.txt", "first before", "first after");
        var arguments = Map.of("files", List.of(first, update(root, "second.txt", "second before", "second after")));
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(artifacts())
                .faultInjector((point, index) -> {
                    int boundary = scenario.equals("completed-drift") ? 1 : 0;
                    if (point == FaultPoint.PATCH_AFTER_MOVE && index == boundary) {
                        Files.setPosixFilePermissions(changed, USER_CHANGED);
                        if (scenario.endsWith("failure")) throw new IOException("Failure after external permission change");
                    }
                }).build()) {
            assertEquals(ToolResult.Outcome.UNKNOWN, invoke(workspace, arguments).outcome());
            assertImages(root, changed, scenario);
            assertTrue(workspace.hasUnknownRecovery());
        }
        try (CodeWorkspace reopened = CodeWorkspace.builder(root).artifactDirectory(artifacts()).build()) {
            assertTrue(reopened.hasUnknownRecovery());
            assertImages(root, changed, scenario);
            var blocked = invoke(reopened, Map.of("files", List.of(
                    update(root, "second.txt", "second", "must not run"))));
            assertEquals(ToolResult.Outcome.UNKNOWN, blocked.outcome());
            assertImages(root, changed, scenario);
        }
    }

    @Test
    void ordinaryFailureStillRollsBackItsOwnUnchangedPrefix() throws Exception {
        Path root = fixture(false);
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(artifacts())
                .faultInjector((point, index) -> {
                    if (point == FaultPoint.PATCH_AFTER_MOVE && index == 0) throw new IOException("Ordinary failure");
                }).build()) {
            var result = invoke(workspace, Map.of("files", List.of(
                    update(root, "first.txt", "first before", "first after"),
                    update(root, "second.txt", "second before", "second after"))));
            assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome());
            assertEquals("first before\n", Files.readString(root.resolve("first.txt")));
            assertEquals("second before\n", Files.readString(root.resolve("second.txt")));
            assertEquals(ORIGINAL, Files.getPosixFilePermissions(root.resolve("first.txt")));
        }
        try (CodeWorkspace reopened = CodeWorkspace.builder(root).artifactDirectory(artifacts()).build()) {
            assertEquals(false, reopened.hasUnknownRecovery());
            assertEquals("first before\n", Files.readString(root.resolve("first.txt")));
            assertEquals("second before\n", Files.readString(root.resolve("second.txt")));
        }
    }

    private void assertImages(Path root, Path changed, String scenario) throws Exception {
        assertEquals("first after\n", Files.readString(root.resolve("first.txt")));
        assertEquals(scenario.equals("completed-drift") ? "second after\n" : "second before\n",
                Files.readString(root.resolve("second.txt")));
        assertEquals(USER_CHANGED, Files.getPosixFilePermissions(changed));
    }

    private Path fixture(boolean createFirst) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Assumptions.assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        if (!createFirst) {
            Files.writeString(root.resolve("first.txt"), "first before\n");
            Files.setPosixFilePermissions(root.resolve("first.txt"), ORIGINAL);
        }
        Files.writeString(root.resolve("second.txt"), "second before\n");
        Files.setPosixFilePermissions(root.resolve("second.txt"), ORIGINAL);
        return root;
    }

    private Path artifacts() { return temporary.resolve("artifacts"); }

    private static Map<String, Object> update(Path root, String name, String before, String after) throws Exception {
        return Map.of("path", name, "expectedSha256", CodeDigests.sha256(Files.readAllBytes(root.resolve(name))),
                "replacements", List.of(Map.of("oldText", before, "newText", after)));
    }

    private static ToolResult invoke(CodeWorkspace workspace, Map<String, ?> arguments) {
        Tool tool = workspace.tools().stream().filter(value -> value.spec().name().equals("apply_patch"))
                .findFirst().orElseThrow();
        return tool.handler().execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"),
                        ToolCallId.of("patch"), "apply_patch", ToolInput.json(CodeJson.write(arguments)), Map.of()),
                new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture().join();
    }
}
