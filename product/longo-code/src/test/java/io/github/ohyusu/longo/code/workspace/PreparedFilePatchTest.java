package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import io.github.ohyusu.longo.code.execution.FaultInjector.SimulatedCrash;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.FileArtifactStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PreparedFilePatchTest {
    @TempDir Path temporary;
    static final Set<PosixFilePermission> MODE = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    static final String OCCURRENCE = digest('1'), PREPARED = digest('2');

    @Test void preparationAndMissingAttemptObservationCreateNothing() throws Exception {
        var paths = workspace("pure");
        byte[] desired = "new".getBytes(StandardCharsets.UTF_8);
        var image = PreparedFilePatch.Image.regular(desired, MODE);
        desired[0] = 'x';
        var patch = PreparedFilePatch.prepare(paths, List.of(new PreparedFilePatch.Change("src/A.java",
                PreparedFilePatch.Image.absent(), image)));
        assertEquals(List.of("src"), patch.createdDirectories());
        assertEquals("new", new String(patch.changes().get(0).after().bytes(), StandardCharsets.UTF_8));
        var artifact = temporary.resolve("absent-artifacts");
        var observed = PatchJournal.observePrepared(paths, artifact, invocation(), OCCURRENCE, PREPARED, patch);
        assertEquals("ABSENT", observed.journalState()); assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, observed.outcome());
        assertFalse(Files.exists(artifact));
        try (var files = Files.list(paths.root())) { assertEquals(0, files.count()); }
    }

    @Test void exactPreparedCreateUpdateDeleteExecutesOnceAndReopensOriginalObservation() throws Exception {
        var paths = workspace("success"); put(paths, "old.txt", "old"); put(paths, "remove.txt", "gone");
        var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "old.txt", "new"),
                new PreparedFilePatch.Change("remove.txt", PreparedFilePatch.readImage(paths, "remove.txt"), PreparedFilePatch.Image.absent()),
                new PreparedFilePatch.Change("a/b/new.txt", PreparedFilePatch.Image.absent(), image("born"))));
        var artifacts = temporary.resolve("success-artifacts"); var moves = new AtomicInteger();
        var journal = journal(paths, artifacts, (point, index) -> { if (point == FaultPoint.PATCH_AFTER_MOVE) moves.incrementAndGet(); });
        var first = journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {});
        assertEquals(PatchJournal.PreparedOutcome.COMPLETED, first.outcome()); assertTrue(first.writerSettled());
        assertEquals("new", Files.readString(paths.root().resolve("old.txt"))); assertFalse(Files.exists(paths.root().resolve("remove.txt")));
        assertEquals("born", Files.readString(paths.root().resolve("a/b/new.txt"))); assertEquals(3, moves.get());
        byte[] original = Files.readAllBytes(journalPath(artifacts));
        var document = CodeJson.object(new String(original, StandardCharsets.UTF_8));
        assertEquals(1, document.get("schemaVersion").intValue());
        assertEquals("PREPARED", document.get("kind").stringValue());
        assertTrue(document.has("prepared"));
        var reopened = journal(paths, artifacts, (point, index) -> { throw new AssertionError("replay performed a write"); });
        assertEquals(first, reopened.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch,
                () -> { throw new AssertionError("replay reached dispatch guard"); }));
        assertEquals(first, PatchJournal.observePrepared(paths, artifacts, invocation(), OCCURRENCE, PREPARED, patch));
        assertArrayEquals(original, Files.readAllBytes(journalPath(artifacts)));
        assertEquals(3, moves.get());
    }

    @Test void sameSizeAndMtimeBeforeDriftPreventsJournalAndAnyTargetWrite() throws Exception {
        var paths = workspace("before-drift"); put(paths, "a", "old");
        var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new")));
        var target = paths.root().resolve("a"); var time = Files.getLastModifiedTime(target);
        Files.writeString(target, "bad"); Files.setLastModifiedTime(target, time);
        var artifacts = temporary.resolve("before-drift-artifacts"); var moves = new AtomicInteger();
        var journal = journal(paths, artifacts, (p, i) -> { if (p == FaultPoint.PATCH_AFTER_MOVE) moves.incrementAndGet(); });
        assertThrows(IOException.class, () -> journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {}));
        assertEquals("bad", Files.readString(target)); assertEquals(0, moves.get()); assertFalse(Files.exists(journalPath(artifacts)));
    }

    @Test void completedHistorySurvivesCurrentAfterDriftAndDoesNotReexecute() throws Exception {
        var paths = workspace("after-drift"); put(paths, "a", "old");
        var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new")));
        var artifacts = temporary.resolve("after-drift-artifacts"); var journal = journal(paths, artifacts, FaultInjector.NONE);
        journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {});
        byte[] original = Files.readAllBytes(journalPath(artifacts)); Path file = paths.root().resolve("a");
        var time = Files.getLastModifiedTime(file); Files.writeString(file, "bad"); Files.setLastModifiedTime(file, time);
        var observed = journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> fail("not a new dispatch"));
        assertEquals("COMPLETED", observed.journalState()); assertTrue(observed.writerSettled());
        assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, observed.outcome()); assertFalse(observed.matchesAfter());
        assertEquals("bad", Files.readString(file)); assertArrayEquals(original, Files.readAllBytes(journalPath(artifacts)));
    }

    @Test void currentWriterGuardIsRequiredBeforeAnyAdmissionAndEveryMutation() throws Exception {
        var paths = workspace("guard"); put(paths, "a", "old");
        var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new")));
        var artifacts = temporary.resolve("guard-artifacts"); var moves = new AtomicInteger();
        var journal = journal(paths, artifacts, (p, i) -> { if (p == FaultPoint.PATCH_AFTER_MOVE) moves.incrementAndGet(); });
        assertThrows(IllegalStateException.class, () -> journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch,
                () -> { throw new IllegalStateException("W revoked"); }));
        assertFalse(Files.exists(journalPath(artifacts))); assertEquals("old", Files.readString(paths.root().resolve("a")));
        var guardCalls = new AtomicInteger();
        var result = journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {
            if (guardCalls.incrementAndGet() == 5) throw new IllegalStateException("W revoked before target write");
        });
        assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, result.outcome()); assertFalse(result.writerSettled());
        assertEquals(0, moves.get()); assertEquals("old", Files.readString(paths.root().resolve("a")));
        assertEquals(result, journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> fail("must observe original")));
    }

    @Test void journalFaultBeforeAndAfterFirstPublicationNeverTurnsAbsenceIntoPermissionToReplay() throws Exception {
        for (int failureIndex : List.of(0, 1)) {
            var paths = workspace("journal-fault-" + failureIndex); put(paths, "a", "old");
            var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new")));
            var artifacts = temporary.resolve("journal-fault-artifacts-" + failureIndex);
            var journal = journal(paths, artifacts, (point, index) -> {
                if (point == FaultPoint.PATCH_JOURNAL_WRITE && index == failureIndex) throw new SimulatedCrash("original writer lost");
            });
            assertThrows(SimulatedCrash.class, () -> journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {}));
            assertEquals("old", Files.readString(paths.root().resolve("a")));
            var before = tree(temporary.resolve("journal-fault-" + failureIndex));
            var observation = PatchJournal.observePrepared(paths, artifacts, invocation(), OCCURRENCE, PREPARED, patch);
            assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, observation.outcome()); assertFalse(observation.writerSettled());
            assertEquals(failureIndex == 0 ? "ABSENT" : "PATCH_CREATED", observation.journalState());
            assertEquals(before, tree(paths.root()));
            if (failureIndex == 1) {
                byte[] original = Files.readAllBytes(journalPath(artifacts));
                assertEquals(observation, journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> fail("no replay")));
                assertArrayEquals(original, Files.readAllBytes(journalPath(artifacts)));
            }
        }
    }

    @Test void partialCommitAndAllNewWithoutCompletionStayUnknownAndRecoveryDoesNotWrite() throws Exception {
        for (int count : List.of(1, 2)) {
            var paths = workspace("move-fault-" + count); put(paths, "a", "old"); put(paths, "b", "old");
            var changes = new ArrayList<PreparedFilePatch.Change>(); changes.add(change(paths, "a", "new"));
            if (count == 2) changes.add(change(paths, "b", "new"));
            var patch = PreparedFilePatch.prepare(paths, changes); var artifacts = temporary.resolve("move-fault-artifacts-" + count);
            var moves = new AtomicInteger();
            var journal = journal(paths, artifacts, (point, index) -> {
                if (point == FaultPoint.PATCH_AFTER_MOVE) { moves.incrementAndGet(); throw new SimulatedCrash("lost after move"); }
            });
            assertThrows(SimulatedCrash.class, () -> journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {}));
            assertEquals("new", Files.readString(paths.root().resolve("a"))); assertEquals("old", Files.readString(paths.root().resolve("b")));
            byte[] original = Files.readAllBytes(journalPath(artifacts)); var before = tree(paths.root());
            var observed = PatchJournal.observePrepared(paths, artifacts, invocation(), OCCURRENCE, PREPARED, patch);
            assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, observed.outcome()); assertFalse(observed.writerSettled());
            assertEquals(count == 1, observed.matchesAfter());
            var reports = journal.recover(); assertEquals("UNKNOWN", reports.get(0).state());
            journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> fail("no replay"));
            assertEquals(before, tree(paths.root())); assertEquals(1, moves.get());
            assertArrayEquals(original, Files.readAllBytes(journalPath(artifacts)));
        }
    }

    @Test void failedCompletionDurabilityCannotReleaseAnAllNewPreparedPatch() throws Exception {
        for (boolean crash : List.of(false, true)) {
            var paths = workspace("completion-force-" + crash);
            put(paths, "a", "old"); put(paths, "remove", "old");
            var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new"),
                    new PreparedFilePatch.Change("remove", PreparedFilePatch.readImage(paths, "remove"), PreparedFilePatch.Image.absent()),
                    new PreparedFilePatch.Change("nested/child/new", PreparedFilePatch.Image.absent(), image("born"))));
            var artifacts = temporary.resolve("completion-force-artifacts-" + crash);
            var moves = new AtomicInteger();
            var original = journal(paths, artifacts, (point, index) -> {
                if (point == FaultPoint.PATCH_AFTER_MOVE) moves.incrementAndGet();
                if (point == FaultPoint.PATCH_BEFORE_COMPLETION_FORCE) {
                    if (crash) throw new SimulatedCrash("lost before the completion durability barrier");
                    throw new IOException("completion durability is unavailable");
                }
            });
            if (crash) {
                assertThrows(SimulatedCrash.class,
                        () -> original.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {}));
            } else {
                var result = original.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {});
                assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, result.outcome());
                assertFalse(result.writerSettled());
            }
            assertEquals(3, moves.get());
            assertEquals("new", Files.readString(paths.root().resolve("a")));
            assertFalse(Files.exists(paths.root().resolve("remove")));
            assertEquals("born", Files.readString(paths.root().resolve("nested/child/new")));
            byte[] retained = Files.readAllBytes(journalPath(artifacts));
            var before = tree(paths.root());
            var observed = PatchJournal.observePrepared(paths, artifacts, invocation(), OCCURRENCE, PREPARED, patch);
            assertTrue(observed.matchesAfter());
            assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, observed.outcome());
            assertFalse(observed.writerSettled());
            var reopened = journal(paths, artifacts, (point, index) -> fail("observation performed a write"));
            assertEquals(observed, reopened.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch,
                    () -> fail("an original uncertain attempt cannot dispatch again")));
            assertEquals("UNKNOWN", reopened.recover().get(0).state());
            assertEquals(before, tree(paths.root()));
            assertArrayEquals(retained, Files.readAllBytes(journalPath(artifacts)));
        }
    }

    @Test void modeZeroIsExactAndPermissionOnlyChangesAreNotSkipped() throws Exception {
        var paths = workspace("mode"); put(paths, "a", "same");
        var before = PreparedFilePatch.readImage(paths, "a");
        var patch = PreparedFilePatch.prepare(paths, List.of(new PreparedFilePatch.Change("a", before,
                PreparedFilePatch.Image.regular(before.bytes(), Set.of()))));
        var artifacts = temporary.resolve("mode-artifacts");
        try {
            var result = journal(paths, artifacts, FaultInjector.NONE).applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {});
            assertEquals(Set.of(), Files.getPosixFilePermissions(paths.root().resolve("a")));
            assertEquals(result, PatchJournal.observePrepared(paths, artifacts, invocation(), OCCURRENCE, PREPARED, patch));
            // A host unable to read mode 000 retains UNKNOWN; observation never chmods it to infer success.
            assertTrue(result.outcome() == PatchJournal.PreparedOutcome.COMPLETED || !result.writerSettled());
        } finally { Files.setPosixFilePermissions(paths.root().resolve("a"), MODE); }
    }

    @Test void originalPreparedPayloadInvocationAndOccurrenceCannotBeSubstituted() throws Exception {
        var paths = workspace("identity"); put(paths, "a", "old");
        var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new")));
        var artifacts = temporary.resolve("identity-artifacts"); var journal = journal(paths, artifacts, FaultInjector.NONE);
        journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {}); byte[] original = Files.readAllBytes(journalPath(artifacts));
        assertThrows(IllegalArgumentException.class, () -> journal.applyPrepared(invocation(), OCCURRENCE, digest('3'), patch, () -> {}));
        var other = new ToolInvocation(RunId.of("other-run"), invocation().turnId(), invocation().callId(), "apply_patch", ToolInput.json("{}"), Map.of());
        assertThrows(IllegalArgumentException.class, () -> journal.applyPrepared(other, OCCURRENCE, PREPARED, patch, () -> {}));
        var altered = PreparedFilePatch.retained(List.of(new PreparedFilePatch.Change("a", patch.changes().get(0).before(), image("bad"))), List.of());
        assertThrows(IllegalArgumentException.class, () -> journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, altered, () -> {}));
        assertEquals("ABSENT", PatchJournal.observePrepared(paths, artifacts, invocation(), digest('4'), PREPARED, patch).journalState());
        assertArrayEquals(original, Files.readAllBytes(journalPath(artifacts))); assertEquals("new", Files.readString(paths.root().resolve("a")));
    }

    @Test void alteredJournalFileMetadataFailsBeforeAnyMutation() throws Exception {
        var paths = workspace("metadata"); put(paths, "a", "old");
        var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new")));
        var artifacts = temporary.resolve("metadata-artifacts"); var journal = journal(paths, artifacts, FaultInjector.NONE);
        journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {});
        Path retained = journalPath(artifacts); String original = Files.readString(retained);
        Files.writeString(retained, original.replace("\"path\":\"a\"", "\"path\":\"b\""));
        assertThrows(IllegalArgumentException.class, () -> journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> fail("no writes")));
        assertFalse(Files.exists(paths.root().resolve("b"))); assertEquals("new", Files.readString(paths.root().resolve("a")));
    }

    @Test void immediateWorkspaceToolUsesTheCurrentJournalKind() throws Exception {
        var paths = workspace("immediate");
        try (CodeWorkspace workspace = CodeWorkspace.builder(paths.root()).build()) {
            var tool = workspace.tools().stream().filter(t -> t.spec().name().equals("write_file")).findFirst().orElseThrow();
            var invocation = new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), "write_file",
                    ToolInput.json(CodeJson.write(Map.of("path", "immediate.txt", "content", "immediate", "expectedSha256", "absent"))), Map.of());
            var result = tool.handler().execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false)).toCompletableFuture().join();
            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome()); assertEquals("immediate", Files.readString(paths.root().resolve("immediate.txt")));
            try (var files = Files.list(workspace.artifactDirectory().resolve("patch-journal"))) {
                Path original = files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow();
                var document = CodeJson.object(Files.readString(original));
                assertEquals(1, document.get("schemaVersion").intValue());
                assertEquals("IMMEDIATE", document.get("kind").stringValue());
                assertFalse(document.has("prepared"));
            }
        }
    }

    @Test void invalidJournalShapeCannotBecomeAnImmediateRecoveryAuthority() throws Exception {
        var paths = workspace("invalid-journal");
        put(paths, "a", "old");
        var patch = PreparedFilePatch.prepare(paths, List.of(change(paths, "a", "new")));
        var artifacts = temporary.resolve("invalid-journal-artifacts");
        var journal = journal(paths, artifacts, (point, index) -> {});
        journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> {});
        Path retained = journalPath(artifacts);
        String original = Files.readString(retained);
        var invalid = new ArrayList<String>();
        invalid.add(original.replace("\"schemaVersion\":1", "\"schemaVersion\":2"));
        invalid.add(original.replace("\"schemaVersion\":1", "\"schemaVersion\":3"));
        invalid.add(original.replace("\"kind\":\"PREPARED\"", "\"kind\":\"IMMEDIATE\""));
        invalid.add(original.replace("\"kind\":\"PREPARED\",", ""));
        invalid.add(original.replace("\"reason\":\"\"", "\"reason\":null"));
        invalid.add(original.replace("\"directories\":[]", "\"directories\":null"));
        invalid.add(original.replace("\"committed\":true", "\"committed\":true,\"unexpected\":true"));
        for (String corrupted : invalid) {
            assertNotEquals(original, corrupted);
            Files.writeString(retained, corrupted);
            assertThrows(IllegalArgumentException.class, () ->
                    journal.applyPrepared(invocation(), OCCURRENCE, PREPARED, patch, () -> fail("no dispatch")));
            var reports = journal.recover();
            assertEquals("UNKNOWN", reports.get(0).state());
            assertEquals("JOURNAL_INVALID", reports.get(0).lastKnownStep());
            assertEquals("new", Files.readString(paths.root().resolve("a")));
            assertEquals(corrupted, Files.readString(retained));
        }
    }

    @Test void aliasesAndBoundsAreRejectedDuringPurePreparation() throws Exception {
        var paths = workspace("aliases"); put(paths, "a", "old");
        Files.createLink(paths.root().resolve("hard-link"), paths.root().resolve("a"));
        assertThrows(IOException.class, () -> PreparedFilePatch.prepare(paths,
                List.of(change(paths, "a", "new"), change(paths, "hard-link", "new"))));
        assertThrows(IllegalArgumentException.class, () -> PreparedFilePatch.retained(List.of(
                new PreparedFilePatch.Change("A", PreparedFilePatch.Image.absent(), image("a")),
                new PreparedFilePatch.Change("a", PreparedFilePatch.Image.absent(), image("b"))), List.of()));
        assertThrows(IllegalArgumentException.class, () -> PreparedFilePatch.prepare(paths,
                Collections.nCopies(33, new PreparedFilePatch.Change("never-created", PreparedFilePatch.Image.absent(), image("new")))));
        assertThrows(IllegalArgumentException.class, () -> new PreparedFilePatch.Change("\ud800", PreparedFilePatch.Image.absent(), image("new")));
        assertEquals("old", Files.readString(paths.root().resolve("a"))); assertFalse(Files.exists(paths.root().resolve("never-created")));
    }

    private WorkspacePaths workspace(String name) throws Exception { return WorkspacePaths.open(Files.createDirectory(temporary.resolve(name))); }
    private static void put(WorkspacePaths paths, String name, String value) throws Exception {
        Files.writeString(paths.root().resolve(name), value); Files.setPosixFilePermissions(paths.root().resolve(name), MODE);
    }
    private static PreparedFilePatch.Image image(String value) { return PreparedFilePatch.Image.regular(value.getBytes(StandardCharsets.UTF_8), MODE); }
    private static PreparedFilePatch.Change change(WorkspacePaths paths, String path, String value) throws Exception {
        return new PreparedFilePatch.Change(path, PreparedFilePatch.readImage(paths, path), image(value));
    }
    private static PatchJournal journal(WorkspacePaths paths, Path artifacts, FaultInjector faults) throws Exception {
        return new PatchJournal(paths, new FileArtifactStore(artifacts, Clock.systemUTC(), Duration.ofDays(1)), artifacts, faults);
    }
    private static ToolInvocation invocation() { return new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), "apply_patch", ToolInput.json("{}"), Map.of()); }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
    private static Path journalPath(Path artifacts) { return artifacts.resolve("patch-journal/" + OCCURRENCE.substring(7) + ".json"); }
    private static Map<String, String> tree(Path root) throws Exception {
        var result = new TreeMap<String, String>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.toList()) result.put(root.relativize(path).toString(), Files.isDirectory(path) ? "directory" : Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
        }
        return result;
    }
}
