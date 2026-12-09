package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.FileArtifactStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PatchJournalCompletedObservationTest {
    private static final Set<PosixFilePermission> MODE = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final String OCCURRENCE = "sha256:" + "1".repeat(64);
    private static final String PREPARED = "sha256:" + "2".repeat(64);

    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedPreparedHistorySurvivesLaterFileOrParentSymlink(boolean parent) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.writeString(root.resolve("existing.txt"), "before\n");
        Files.setPosixFilePermissions(root.resolve("existing.txt"), MODE);
        WorkspacePaths paths = WorkspacePaths.open(root);
        PreparedFilePatch patch = PreparedFilePatch.prepare(paths, List.of(
                new PreparedFilePatch.Change("existing.txt", PreparedFilePatch.readImage(paths, "existing.txt"), image("after\n")),
                new PreparedFilePatch.Change("generated/a.txt", PreparedFilePatch.Image.absent(), image("created a\n")),
                new PreparedFilePatch.Change("generated/b.txt", PreparedFilePatch.Image.absent(), image("created b\n"))));
        Path artifacts = temporary.resolve("artifacts");
        AtomicInteger moves = new AtomicInteger();
        PatchJournal original = journal(paths, artifacts, (point, index) -> {
            if (point == FaultPoint.PATCH_AFTER_MOVE) moves.incrementAndGet();
        });
        var completed = original.applyPrepared(invocation("prepared"), OCCURRENCE, PREPARED, patch, () -> {});
        assertEquals(PatchJournal.PreparedOutcome.COMPLETED, completed.outcome());
        assertTrue(completed.writerSettled());
        assertEquals(3, moves.get());
        Path journal = artifacts.resolve("patch-journal/" + OCCURRENCE.substring(7) + ".json");
        byte[] retained = Files.readAllBytes(journal);
        Path external = replaceWithExternalSymlink(root, parent);

        PatchJournal reopened = journal(paths, artifacts, (point, index) -> fail("observation performed a write"));
        for (int observation = 0; observation < 2; observation++) {
            var current = PatchJournal.observePrepared(paths, artifacts, invocation("prepared"), OCCURRENCE, PREPARED, patch);
            assertEquals("COMPLETED", current.journalState());
            assertTrue(current.writerSettled());
            assertFalse(current.matchesAfter());
            assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, current.outcome());
            assertEquals(current, reopened.applyPrepared(invocation("prepared"), OCCURRENCE, PREPARED, patch,
                    () -> fail("the original occurrence must never dispatch again")));
            assertEquals("UNKNOWN", reopened.recover().get(0).state());
            assertArrayEquals(retained, Files.readAllBytes(journal));
            assertExternalUnchanged(root, external, parent);
        }
        assertEquals(3, moves.get());
        assertEquals("after\n", Files.readString(root.resolve("existing.txt")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedImmediateHistoryDoesNotBlockUnrelatedWritesAfterLaterSymlink(boolean parent) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.writeString(root.resolve("existing.txt"), "before\n");
        Path artifacts = temporary.resolve("artifacts");
        try (CodeWorkspace original = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            ToolResult result = invoke(original, "original", Map.of("files", List.of(
                    Map.of("path", "existing.txt", "expectedSha256", CodeDigests.sha256("before\n"),
                            "replacements", List.of(Map.of("oldText", "before", "newText", "after"))),
                    Map.of("path", "generated/a.txt", "expectedSha256", "absent", "content", "created a\n"),
                    Map.of("path", "generated/b.txt", "expectedSha256", "absent", "content", "created b\n"))));
            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome());
        }
        Path journal;
        try (var journals = Files.list(artifacts.resolve("patch-journal"))) {
            journal = journals.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
        }
        byte[] retained = Files.readAllBytes(journal);
        assertEquals("COMPLETED", CodeJson.object(Files.readString(journal)).get("state").stringValue());
        Path external = replaceWithExternalSymlink(root, parent);

        for (int reopening = 0; reopening < 2; reopening++) {
            try (CodeWorkspace reopened = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
                assertFalse(reopened.hasUnknownRecovery(), "a later user path change does not invalidate settled history");
                ToolResult result = invoke(reopened, "later-" + reopening, Map.of("files", List.of(
                        Map.of("path", "unrelated-" + reopening + ".txt", "expectedSha256", "absent", "content", "new task\n"))));
                assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome());
                assertEquals("new task\n", Files.readString(root.resolve("unrelated-" + reopening + ".txt")));
                assertArrayEquals(retained, Files.readAllBytes(journal));
                assertExternalUnchanged(root, external, parent);
            }
        }
        assertEquals("after\n", Files.readString(root.resolve("existing.txt")));
    }

    private Path replaceWithExternalSymlink(Path root, boolean parent) throws Exception {
        Path external = Files.createDirectory(temporary.resolve("external"));
        Files.writeString(external.resolve("a.txt"), "created a\n");
        Files.writeString(external.resolve("b.txt"), "created b\n");
        for (String file : List.of("a.txt", "b.txt")) Files.setPosixFilePermissions(external.resolve(file), MODE);
        // Matching external bytes and permissions must not turn a changed path into the original after-image.
        if (parent) {
            Files.move(root.resolve("generated"), root.resolve("retained-generated"));
            Files.createSymbolicLink(root.resolve("generated"), external);
        } else {
            Files.move(root.resolve("generated/a.txt"), root.resolve("retained-a.txt"));
            Files.createSymbolicLink(root.resolve("generated/a.txt"), external.resolve("a.txt"));
        }
        return external;
    }

    private static void assertExternalUnchanged(Path root, Path external, boolean parent) throws Exception {
        assertTrue(Files.isSymbolicLink(root.resolve(parent ? "generated" : "generated/a.txt")));
        assertEquals("created a\n", Files.readString(external.resolve("a.txt")));
        assertEquals("created b\n", Files.readString(external.resolve("b.txt")));
        assertEquals(MODE, Files.getPosixFilePermissions(external.resolve("a.txt")));
        assertEquals(MODE, Files.getPosixFilePermissions(external.resolve("b.txt")));
    }

    private static PreparedFilePatch.Image image(String value) {
        return PreparedFilePatch.Image.regular(value.getBytes(StandardCharsets.UTF_8), MODE);
    }

    private static PatchJournal journal(WorkspacePaths paths, Path artifacts, FaultInjector faults) throws Exception {
        return new PatchJournal(paths, new FileArtifactStore(artifacts, Clock.systemUTC(), Duration.ofDays(1)), artifacts, faults);
    }

    private static ToolInvocation invocation(String call) {
        return new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of(call), "apply_patch", ToolInput.json("{}"), Map.of());
    }

    private static ToolResult invoke(CodeWorkspace workspace, String call, Map<String, ?> arguments) {
        var tool = workspace.tools().stream().filter(value -> value.spec().name().equals("apply_patch")).findFirst().orElseThrow();
        return tool.handler().execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of(call),
                        "apply_patch", ToolInput.json(CodeJson.write(arguments)), Map.of()),
                new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false)).toCompletableFuture().join();
    }
}
