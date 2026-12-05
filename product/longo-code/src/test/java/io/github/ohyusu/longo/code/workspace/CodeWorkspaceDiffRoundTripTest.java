package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class CodeWorkspaceDiffRoundTripTest {
    @TempDir
    Path temporary;

    @ParameterizedTest(name = "{0}")
    @MethodSource("textChanges")
    void retainedPatchRecreatesExactFileBytes(String name, String path, String before, String after,
            int additions, int deletions) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows")
                && (path.contains("\"") || path.contains("\n") || path.contains("\t")),
                "This fixture name requires POSIX file-name support");
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        git(root, "init");
        Path file = root.resolve(path);
        replace(file, before);
        try (CodeWorkspace workspace = CodeWorkspace.builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .build()) {
            var baseline = workspace.openingFileStates(List.of(path));
            replace(file, after);
            var changes = new CodeRunOutcome.ChangeSet(workspace.productSnapshot().changedFiles(), false);
            var entries = workspace.workspaceDiff(changes, baseline, "diff-round-trip");
            assertThat(entries).hasSize(1);
            var entry = entries.get(0);
            assertThat(entry.patchAvailable()).as(entry.unavailableReason()).isTrue();
            assertThat(entry.additions()).isEqualTo(additions);
            assertThat(entry.deletions()).isEqualTo(deletions);
            byte[] retained = workspace.readArtifact(entry.patchUri(), 0, 1_048_576).bytes();
            assertThat(retained).hasSize((int) entry.patchBytes());
            Path patch = temporary.resolve("retained.patch");
            Files.write(patch, retained);
            replace(file, before);
            git(root, "apply", "--whitespace=nowarn", patch.toString());
            assertThat(Files.exists(file)).isEqualTo(after != null);
            if (after != null) {
                assertThat(Files.readAllBytes(file)).containsExactly(after.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void emptyFileExistenceChangeRetainsDigestsWithoutClaimingATextPatch(boolean creation) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path file = root.resolve("empty.txt");
        replace(file, creation ? null : "");
        try (CodeWorkspace workspace = CodeWorkspace.builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .build()) {
            var baseline = workspace.openingFileStates(List.of("empty.txt"));
            replace(file, creation ? "" : null);
            var changes = new CodeRunOutcome.ChangeSet(workspace.productSnapshot().changedFiles(), false);
            var entries = workspace.workspaceDiff(changes, baseline, "empty-file");
            assertThat(entries).hasSize(1);
            var entry = entries.get(0);
            assertThat(entry.baselineDigest()).isNotEqualTo(entry.currentDigest());
            assertThat(entry.patchAvailable()).isFalse();
            assertThat(entry.patchUri()).isEmpty();
            assertThat(entry.patchBytes()).isZero();
            assertThat(entry.additions()).isEqualTo(-1);
            assertThat(entry.deletions()).isEqualTo(-1);
            assertThat(entry.unavailableReasonCode()).isEqualTo(CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE);
        }
    }

    static Stream<Arguments> textChanges() {
        return Stream.of(
                Arguments.of("LF edit", "file.txt", "alpha\nbeta\n", "alpha\ngamma\n", 1, 1),
                Arguments.of("CRLF edit", "file.txt", "alpha\r\nbeta\r\n", "alpha\r\ngamma\r\n", 1, 1),
                Arguments.of("CRLF to LF", "file.txt", "alpha\r\nbeta\r\n", "alpha\nbeta\n", 2, 2),
                Arguments.of("LF to CRLF", "file.txt", "alpha\nbeta\n", "alpha\r\nbeta\r\n", 2, 2),
                Arguments.of("unterminated edit", "file.txt", "alpha\nbeta", "alpha\ngamma", 1, 1),
                Arguments.of("add final LF", "file.txt", "alpha", "alpha\n", 1, 1),
                Arguments.of("remove final LF", "file.txt", "alpha\n", "alpha", 1, 1),
                Arguments.of("preserve bare CR", "file.txt", "alpha\rbeta\nend", "alpha\rgamma\nend", 1, 1),
                Arguments.of("create file", "new.txt", null, "alpha\r\nbeta", 2, 0),
                Arguments.of("delete file", "old.txt", "alpha\r\nbeta", null, 0, 2),
                Arguments.of("empty existing file", "file.txt", "alpha\n", "", 0, 1),
                Arguments.of("fill existing empty file", "file.txt", "", "alpha\n", 1, 0),
                Arguments.of("quoted Unicode path", "space \u6587\".txt", "before\n", "after\n", 1, 1),
                Arguments.of("control characters in path", "line\nand\ttab.txt", "before\n", "after\n", 1, 1),
                Arguments.of("separate hunks with unterminated context", "file.txt",
                        "a\nb\nc\nd\ne\nf\ng\nh\ni\nj\nk\nl",
                        "A\nb\nc\nd\ne\nf\ng\nh\ni\nj\nk\nL", 2, 2));
    }

    private static void replace(Path file, String content) throws Exception {
        if (content == null) {
            Files.deleteIfExists(file);
        } else {
            Files.writeString(file, content, StandardCharsets.UTF_8);
        }
    }

    private void git(Path root, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", root.toString(), "-c", "core.autocrlf=false",
                "-c", "core.hooksPath=/dev/null"));
        command.addAll(Arrays.asList(arguments));
        Path log = temporary.resolve("git-command.log");
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        Process process = builder.start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).as("Git fixture completed").isTrue();
            assertThat(process.exitValue()).as(Files.readString(log)).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
