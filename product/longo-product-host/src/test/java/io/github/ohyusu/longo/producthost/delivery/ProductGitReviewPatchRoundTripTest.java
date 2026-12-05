package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ProductGitReviewPatchRoundTripTest {
    @TempDir
    Path temporary;

    @ParameterizedTest(name = "{0}")
    @MethodSource("textChanges")
    void originalBaseReviewPatchRecreatesExactFileBytes(String name, String before, String after,
            int additions, int deletions) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("repository"));
        Path file = root.resolve("review \u6587.txt");
        String base = baseline(root, file, before);
        replace(file, after);
        var service = new ProductGitDeliveryService(root, (session, run) -> Optional.empty(), Optional.empty(),
                AppProtocol.GitDeliveryTargetKind.LOCAL);
        var files = service.reviewFiles(base);
        assertThat(files).hasSize(1);
        var review = files.get(0);
        assertThat(review.additions()).isEqualTo(additions);
        assertThat(review.deletions()).isEqualTo(deletions);
        assertThat(review.patch()).isNotBlank();
        Path patch = temporary.resolve("review.patch");
        Files.writeString(patch, review.patch(), StandardCharsets.UTF_8);
        replace(file, before);
        git(root, "apply", "--whitespace=nowarn", patch.toString());
        assertThat(Files.exists(file)).isEqualTo(after != null);
        if (after != null) {
            assertThat(Files.readAllBytes(file)).containsExactly(after.getBytes(StandardCharsets.UTF_8));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void emptyFileExistenceChangeHasNoPretendTextPatch(boolean creation) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("repository"));
        Path file = root.resolve("empty.txt");
        String base = baseline(root, file, creation ? null : "");
        replace(file, creation ? "" : null);
        var service = new ProductGitDeliveryService(root, (session, run) -> Optional.empty(), Optional.empty(),
                AppProtocol.GitDeliveryTargetKind.LOCAL);
        var files = service.reviewFiles(base);
        assertThat(files).hasSize(1);
        var review = files.get(0);
        assertThat(review.evidence().baselineDigest()).isNotEqualTo(review.evidence().currentDigest());
        assertThat(review.patch()).isEmpty();
        assertThat(review.additions()).isEqualTo(-1);
        assertThat(review.deletions()).isEqualTo(-1);
    }

    static Stream<Arguments> textChanges() {
        return Stream.of(
                Arguments.of("LF edit", "alpha\nbeta\n", "alpha\ngamma\n", 1, 1),
                Arguments.of("CRLF edit", "alpha\r\nbeta\r\n", "alpha\r\ngamma\r\n", 1, 1),
                Arguments.of("CRLF to LF", "alpha\r\nbeta\r\n", "alpha\nbeta\n", 2, 2),
                Arguments.of("unterminated edit", "alpha\nbeta", "alpha\ngamma", 1, 1),
                Arguments.of("add final LF", "alpha", "alpha\n", 1, 1),
                Arguments.of("remove final LF", "alpha\n", "alpha", 1, 1),
                Arguments.of("create file", null, "alpha\r\nbeta", 2, 0),
                Arguments.of("delete file", "alpha\r\nbeta", null, 0, 2),
                Arguments.of("empty existing file", "alpha\n", "", 0, 1),
                Arguments.of("fill existing empty file", "", "alpha\n", 1, 0));
    }

    private String baseline(Path root, Path file, String content) throws Exception {
        git(root, "init");
        git(root, "config", "user.name", "CompileFlow Test");
        git(root, "config", "user.email", "compileflow@example.test");
        replace(file, content);
        git(root, "add", "--all");
        git(root, "commit", "--allow-empty", "-m", "original base");
        return git(root, "rev-parse", "HEAD").strip();
    }

    private static void replace(Path file, String content) throws Exception {
        if (content == null) {
            Files.deleteIfExists(file);
        } else {
            Files.writeString(file, content, StandardCharsets.UTF_8);
        }
    }

    private String git(Path root, String... arguments) throws Exception {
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
            String output = Files.readString(log);
            assertThat(process.exitValue()).as(output).isZero();
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
