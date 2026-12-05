package io.github.ohyusu.longo.producthost.evidence;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.harness.session.SessionId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class ProductReviewReferenceResolverTest {
    @TempDir
    Path temporary;

    @Test
    void resolvesDeletedFileOldSideWithoutRequiringCurrentWorkspaceContent() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        SessionId session = SessionId.of("session-deleted-review");
        RunId run = RunId.of("run-deleted-review");
        String patch =
                "--- a/src/Removed.java\n" + "+++ /dev/null\n" + "@@ -1,2 +0,0 @@\n" + "-class Removed {}\n"
                + "-// legacy behavior\n";
        Retained retained = retain(workspace, session, run, "src/Removed.java", patch, "a".repeat(64), "absent", 0, 2);

        ProductReviewReferenceResolver.ResolvedReviewReference resolved = retained
            .catalog()
            .resolve(session.value(), run.value(), "src/Removed.java", retained.patchDigest(), "old", 1, "old", 2);

        assertThat(Files.exists(workspace.resolve("src/Removed.java"))).isFalse();
        assertThat(resolved.context()).contains("old:1\t\"-class Removed {}\"").contains(
                "old:2\t\"-// legacy behavior\"");
        assertThatThrownBy(() -> retained
            .catalog()
            .resolve(session.value(), run.value(), "src/Removed.java", retained.patchDigest(), "old", 3, "old", 3))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not present");
    }

    @Test
    void rejectsSelectionsBeyondTheBoundBeforeTheyReachTheModel() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-large"));
        SessionId session = SessionId.of("session-large-review");
        RunId run = RunId.of("run-large-review");
        StringBuilder patch =
                new StringBuilder()
            .append("--- a/src/Large.java\n")
            .append("+++ /dev/null\n")
            .append("@@ -1,201 +0,0 @@\n");
        for (int line = 1; line <= 201; line++) {
            patch.append("-line ").append(line).append('\n');
        }
        Retained retained =
                retain(workspace, session, run, "src/Large.java", patch.toString(), "b".repeat(64), "absent", 0, 201);

        assertThatThrownBy(() -> retained
            .catalog()
            .resolve(session.value(), run.value(), "src/Large.java", retained.patchDigest(), "old", 1, "old", 201))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("200-row");
    }

    @Test
    void resolvesOneRowFromAValidWorkspaceDiffLargerThanOneArtifactPage() throws Exception {
        Retained retained = retainLargeWorkspacePatch();

        var resolved = retained.catalog().resolve("session-multipage-review", "run-multipage-review", "Large.txt",
                retained.patchDigest(), "new", 1, "new", 1);

        assertThat(resolved.context()).contains("new:1\t\"+new\"").hasSizeLessThan(1_024);
    }

    @Test
    void rejectsCorruptionBeyondTheFirstPageEvenWhenThatTailIsNotSelected() throws Exception {
        Retained retained = retainLargeWorkspacePatch();
        Path artifact;
        try (var files = Files.walk(retained.state())) {
            artifact = files.filter(path -> path.getFileName().toString().endsWith(".data")).findFirst().orElseThrow();
        }
        long tail = Files.size(artifact) - 8;
        assertThat(tail).isGreaterThan(1_048_576);
        try (var channel = FileChannel.open(artifact, StandardOpenOption.WRITE)) {
            channel.position(tail);
            assertThat(channel.write(ByteBuffer.wrap(new byte[] {'x'}))).isEqualTo(1);
            channel.force(true);
        }

        assertThatThrownBy(() -> retained.catalog().resolve("session-multipage-review", "run-multipage-review",
                "Large.txt", retained.patchDigest(), "new", 1, "new", 1))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("integrity");
    }

    private Retained retainLargeWorkspacePatch() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-multipage"));
        String before = "old\n" + "a".repeat(512 * 1_024 - 5) + "\n";
        String after = "new\nb" + "é".repeat((512 * 1_024 - 6) / 2) + "\n";
        assertThat(before.getBytes(StandardCharsets.UTF_8)).hasSize(512 * 1_024);
        assertThat(after.getBytes(StandardCharsets.UTF_8)).hasSize(512 * 1_024);
        Path changed = workspace.resolve("Large.txt");
        Files.writeString(changed, before);
        SessionId session = SessionId.of("session-multipage-review");
        RunId run = RunId.of("run-multipage-review");
        try (CodeWorkspace code = CodeWorkspace.builder(workspace)
            .artifactDirectory(temporary.resolve("workspace-artifacts")).build()) {
            var baseline = code.openingFileStates(List.of("Large.txt"));
            Files.writeString(changed, after);
            var changes = new CodeRunOutcome.ChangeSet(
                    Map.of("Large.txt", CodeDigests.sha256(after.getBytes(StandardCharsets.UTF_8))), false);
            var entries = code.workspaceDiff(changes, baseline, run.value());
            assertThat(entries).hasSize(1);
            var diff = entries.get(0);
            assertThat(diff.patchAvailable()).isTrue();
            assertThat(diff.patchBytes()).isGreaterThan(1_048_576);
            assertThat(diff.additions()).isEqualTo(2);
            assertThat(diff.deletions()).isEqualTo(2);
            byte[] firstPage = code.readArtifact(diff.patchUri(), 0, 1_048_576).bytes();
            byte[] nextByte = code.readArtifact(diff.patchUri(), 1_048_576, 1).bytes();
            assertThat(firstPage[firstPage.length - 1] & 0xff).isEqualTo(0xc3);
            assertThat(nextByte[0] & 0xff).isEqualTo(0xa9);
            return retain(workspace, session, run, diff, code::readArtifact);
        }
    }

    private Retained retain(Path workspace, SessionId session, RunId run, String path, String patchText,
            String baselineDigest, String currentDigest, int additions, int deletions) throws Exception {
        byte[] patch = patchText.getBytes(StandardCharsets.UTF_8);
        String patchDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(patch));
        String uri = "artifact://" + patchDigest.substring(0, 32);
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry(path, baselineDigest, currentDigest, additions,
                deletions, uri, patchDigest, patch.length, true, "", "");
        return retain(workspace, session, run, diff, (requested, offset, maximum) -> {
            int start = Math.toIntExact(offset);
            int end = Math.min(patch.length, start + maximum);
            return new CodeArtifactPage(uri, patchDigest, patch.length, offset, Arrays.copyOfRange(patch, start, end),
                    end == patch.length);
        });
    }

    private Retained retain(Path workspace, SessionId session, RunId run, CodeWorkspaceDiffEntry diff,
            ProductRunEvidenceStore.ArtifactSource source) throws Exception {
        Path state = Files.createDirectory(temporary.resolve("state-" + run.value()));
        if (state.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
        }
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);
        store.write(new CodeSessionRunEvidence(session, 2, run, Instant.parse("2026-08-17T09:00:00Z"),
                CodeSessionRunEvidence.TerminalType.COMPLETED,
                Map.of("runtimeTermination", "COMPLETED", "changeCount", 1, "changeEvidenceTruncated", false,
                        "artifacts", List.of()), List.of(diff)), source);
        return new Retained(new ProductReviewReferenceResolver(store), diff.patchDigest(), state);
    }

    private record Retained(ProductReviewReferenceResolver catalog, String patchDigest, Path state) {}
}
