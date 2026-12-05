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
import io.github.ohyusu.longo.code.execution.FaultInjector.SimulatedCrash;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatchJournalRecoveryPermissionsTest {
    private static final Set<PosixFilePermission> ORIGINAL = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final Set<PosixFilePermission> USER_CHANGED = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"first.txt", "second.txt"})
    void recoveryPreservesUserPermissionChangesAndEveryInterruptedImage(String changedName) throws Exception {
        Path root = interruptedPatch();
        Path changed = root.resolve(changedName);
        Files.setPosixFilePermissions(changed, USER_CHANGED);

        // Both a committed after-image and an uncommitted before-image belong
        // to the same interrupted operation. A user change to either blocks rollback.
        for (int reopening = 0; reopening < 2; reopening++) {
            try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts()).build()) {
                assertEquals("first after\n", Files.readString(root.resolve("first.txt")));
                assertEquals("second before\n", Files.readString(root.resolve("second.txt")));
                assertEquals(USER_CHANGED, Files.getPosixFilePermissions(changed));
                assertTrue(recovered.evidenceJson().contains("UNKNOWN"));
                ToolResult blocked = invoke(recovered, Map.of("files", List.of(
                        update(root, "second.txt", "second before", "must not run"))));
                assertEquals(ToolResult.Outcome.UNKNOWN, blocked.outcome());
                assertEquals("second before\n", Files.readString(root.resolve("second.txt")));
            }
        }
    }

    @Test
    void recoveryStillRestoresAnUnchangedInterruptedPrefix() throws Exception {
        Path root = interruptedPatch();
        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts()).build()) {
            assertEquals("first before\n", Files.readString(root.resolve("first.txt")));
            assertEquals("second before\n", Files.readString(root.resolve("second.txt")));
            assertEquals(ORIGINAL, Files.getPosixFilePermissions(root.resolve("first.txt")));
            assertEquals(ORIGINAL, Files.getPosixFilePermissions(root.resolve("second.txt")));
            assertTrue(recovered.evidenceJson().contains("ROLLED_BACK"));
        }
    }

    private Path interruptedPatch() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Assumptions.assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        Files.writeString(root.resolve("first.txt"), "first before\n");
        Files.writeString(root.resolve("second.txt"), "second before\n");
        for (String name : List.of("first.txt", "second.txt")) {
            Files.setPosixFilePermissions(root.resolve(name), ORIGINAL);
        }
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(artifacts())
                .faultInjector((point, index) -> {
                    if (point == FaultPoint.PATCH_AFTER_MOVE && index == 0) {
                        throw new SimulatedCrash("interrupted after first file");
                    }
                }).build()) {
            assertThrows(SimulatedCrash.class, () -> invoke(workspace, Map.of("files", List.of(
                    update(root, "first.txt", "first before", "first after"),
                    update(root, "second.txt", "second before", "second after")))));
        }
        assertEquals("first after\n", Files.readString(root.resolve("first.txt")));
        assertEquals("second before\n", Files.readString(root.resolve("second.txt")));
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
