package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class WorkspaceReadToolsTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLateMatchInCompactJsonSuppliesTheValueForAnExactEdit(boolean regex) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path config = root.resolve("config.json");
        String entry = "\"mode\":\"legacy\"";
        String configText = "{\"padding\":\"" + "😀".repeat(80_000) + "\"," + entry
                + ",\"tail\":\"" + "📦".repeat(300) + "\"}";
        Files.writeString(config, configText);
        try (var workspace = CodeWorkspace.builder(root).artifactDirectory(temporary.resolve("artifacts")).build()) {
            String entryPattern = "\"mode\":\"[^\"]+\"";
            var search = call(workspace.tools(), "search_files", Map.of("path", "config.json",
                    "query", regex ? entryPattern : "\"mode\"", "regex", regex));
            var match = CodeJson.object(search.structuredJson().orElseThrow()).path("matches").get(0);
            assertThat(match.path("column").intValue()).isEqualTo(configText.indexOf(entry) + 1);
            String snippet = match.path("snippet").stringValue();
            assertThat(snippet).startsWith("…").endsWith("…").contains(entry).hasSizeLessThanOrEqualTo(500);
            assertThat(configText).contains(snippet.substring(1, snippet.length() - 1));
            var observed = java.util.regex.Pattern.compile(entryPattern).matcher(snippet);
            assertThat(observed.find()).isTrue();
            var edited = call(workspace.tools(), "edit_file", Map.of("path", "config.json",
                    "oldText", observed.group(), "newText", "\"mode\":\"current\"",
                    "expectedSha256", match.path("sha256").stringValue()));
            assertThat(edited.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(config)).isEqualTo(configText.replace(entry, "\"mode\":\"current\""));
        }
    }

    @Test void boundedSearchWindowsKeepCompleteCodePointsAndMarkOnlyOmittedSides() {
        assertThat(WorkspaceTextCodec.matchSnippet("short", 2, 3, 8)).isEqualTo("short");
        assertThat(WorkspaceTextCodec.matchSnippet("abcdef😀xyz", 0, 1, 8)).isEqualTo("abcdef…");
        assertThat(WorkspaceTextCodec.matchSnippet("abc😀defgh", 10, 10, 8)).isEqualTo("…😀defgh");
        assertThat(WorkspaceTextCodec.matchSnippet("xyzabcdefg", 3, 10, 8)).isEqualTo("…abcdefg");
        assertThat(WorkspaceTextCodec.matchSnippet("xyzabcdefghijklmno", 3, 13, 8)).isEqualTo("…abcdef…");
    }

    @Test void allReadsLeaveTheCompleteTreeAndUnresolvedArtifactsUntouched() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Files.writeString(root.resolve("a.txt"), "alpha\nbeta\n");
        Files.createDirectories(root.resolve("nested"));
        Files.writeString(root.resolve("nested/b.txt"), "beta\n");
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(root.resolve(".git/config"), "secret");
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Files.writeString(artifacts.resolve("patch-journal.json"), "incomplete retained journal: do not recover");
        Map<String, String> before = tree(root);
        var tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), artifacts);
        assertThat(tools).extracting(t -> t.spec().name())
                .containsExactly("read_file", "read_files", "list_files", "search_files");
        assertThat(call(tools, "read_file", Map.of("path", "a.txt")).outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        var batch = call(tools, "read_files", Map.of("files", List.of(Map.of("path", "nested/b.txt"), Map.of("path", "a.txt"))));
        assertThat(batch.structuredJson().orElseThrow()).contains("nested/b.txt", "a.txt");
        var listed = call(tools, "list_files", Map.of("recursive", true));
        assertThat(listed.structuredJson().orElseThrow()).contains("nested/b.txt").doesNotContain("patch-journal.json", ".git/config");
        var searched = call(tools, "search_files", Map.of("query", "beta"));
        assertThat(searched.structuredJson().orElseThrow()).contains("a.txt", "nested/b.txt");
        assertThat(tree(root)).isEqualTo(before);
    }

    @Test void contractsAndResultsMatchTheExistingLocalReadAlgorithms() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Files.writeString(root.resolve("a.txt"), "α\r\nbeta\nend");
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts")).toRealPath();
        try (var local = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            var bound = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), artifacts);
            var declarations = WorkspaceTools.readOnlyDeclarations();
            for (int i = 0; i < bound.size(); i++) {
                var tool = bound.get(i);
                assertThat(tool.spec()).isEqualTo(local.tools().get(i).spec()).isEqualTo(declarations.get(i).spec());
                assertThat(tool.timeout()).isEqualTo(local.tools().get(i).timeout());
                assertThat(tool.effectKind()).isEqualTo(EffectKind.READ_ONLY);
            }
            Map<String, Map<String, ?>> inputs = Map.of(
                    "read_file", Map.of("path", "a.txt", "maxBytes", 4),
                    "read_files", Map.of("files", List.of(Map.of("path", "missing"), Map.of("path", "a.txt"))),
                    "list_files", Map.of("recursive", true),
                    "search_files", Map.of("query", "b.*", "regex", true));
            for (var entry : inputs.entrySet()) {
                var original = call(local.tools(), entry.getKey(), entry.getValue());
                var actual = call(bound, entry.getKey(), entry.getValue());
                assertThat(actual.outcome()).isEqualTo(original.outcome());
                assertThat(actual.structuredJson()).isEqualTo(original.structuredJson());
            }
        }
    }

    @Test void retainedArtifactsEscapesSymlinksAndGitRemainInaccessible() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Path artifacts = Files.createDirectory(root.resolve("private"));
        Files.writeString(artifacts.resolve("secret"), "private retained bytes");
        Files.writeString(temporary.resolve("outside"), "outside bytes");
        Files.createSymbolicLink(root.resolve("link"), temporary.resolve("outside"));
        Files.createDirectory(root.resolve(".git"));
        Files.writeString(root.resolve(".git/config"), "git secret");
        var tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), artifacts);
        for (String path : List.of("private/secret", "../outside", "link", ".git/config")) {
            var result = call(tools, "read_file", Map.of("path", path));
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.structuredJson().orElse("")).doesNotContain("private retained bytes", "outside bytes", "git secret");
        }
    }

    @Test void declarationsCannotExecuteWithoutAnOriginalWorkspace() {
        assertThatThrownBy(() -> call(WorkspaceTools.readOnlyDeclarations(), "read_file", Map.of("path", "x")))
                .hasRootCauseInstanceOf(IllegalStateException.class);
    }

    @Test void replacingTheOriginalRootWithASymlinkCannotRedirectARead() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Files.writeString(root.resolve("a.txt"), "original");
        Path other = Files.createDirectory(temporary.resolve("other")).toRealPath();
        Files.writeString(other.resolve("a.txt"), "foreign");
        var tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), temporary.resolve("artifacts").toAbsolutePath().normalize());
        Files.move(root, temporary.resolve("retained"));
        Files.createSymbolicLink(root, other);
        assertThatThrownBy(() -> call(tools, "read_file", Map.of("path", "a.txt")))
                .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(other.resolve("a.txt"))).isEqualTo("foreign");
    }

    @Test void anExpiredBatchWaitsForEveryAdmittedReaderBeforeReturning() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("deadline-workspace")).toRealPath();
        Files.writeString(root.resolve("a.txt"), "alpha");
        Files.writeString(root.resolve("b.txt"), "beta");
        var tool = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), temporary.resolve("artifacts"))
                .stream().filter(value -> value.spec().name().equals("read_files")).findFirst().orElseThrow();
        var invocation = new ToolInvocation(RunId.of("deadline-run"), TurnId.of("deadline-turn"),
                ToolCallId.of("deadline-call"), "read_files", ToolInput.json(CodeJson.write(Map.of("files",
                List.of(Map.of("path", "missing"), Map.of("path", "a.txt"), Map.of("path", "b.txt"))))), Map.of());
        var readersEntered = new CountDownLatch(2);
        var releaseReaders = new CountDownLatch(1);
        var collectorEntered = new CountDownLatch(1);
        var releaseCollector = new CountDownLatch(1);
        var owner = new AtomicReference<Thread>();
        var deadline = new AtomicReference<Instant>();
        var ownerChecks = new AtomicInteger();
        var caller = Executors.newSingleThreadExecutor();
        try {
            var result = caller.submit(() -> {
                owner.set(Thread.currentThread());
                Instant expires = Instant.now().plusSeconds(2);
                deadline.set(expires);
                return tool.handler().execute(invocation, new ToolExecutionContext(expires, () -> {
                    if (Thread.currentThread() == owner.get()) {
                        if (ownerChecks.incrementAndGet() == 2) {
                            collectorEntered.countDown();
                            awaitLatch(releaseCollector);
                        }
                    } else {
                        readersEntered.countDown();
                        awaitLatch(releaseReaders);
                    }
                    return false;
                })).toCompletableFuture().join();
            });
            try {
                assertThat(readersEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(collectorEntered.await(5, TimeUnit.SECONDS)).isTrue();
                long remaining = java.time.Duration.between(Instant.now(), deadline.get().plusMillis(1)).toNanos();
                if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining);
                releaseCollector.countDown();
                // Deadline rejection cannot settle the synchronous Tool while its other readers remain admitted.
                assertThatThrownBy(() -> result.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            } finally {
                releaseCollector.countDown();
                releaseReaders.countDown();
            }
            assertThat(result.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        } finally {
            releaseCollector.countDown();
            releaseReaders.countDown();
            caller.shutdownNow();
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("reader settlement test did not advance");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("reader settlement test was interrupted", interrupted);
        }
    }

    @Test
    void listAndSearchReturnTheSameUtf8PayloadAcrossJvmStarts() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.writeString(root.resolve("z.txt"), "needle 后\n");
        Files.writeString(root.resolve("a.txt"), "needle 前\n");
        String expected = ReadPayloadProbe.run(root);
        var lines = expected.lines().toList();
        var listing = CodeJson.object(lines.get(0));
        var search = CodeJson.object(lines.get(1));
        assertThat(listing.get("limits").propertyNames()).containsExactly("depth", "results", "directoryEntries",
                "outputBytes");
        assertThat(search.get("limits").propertyNames()).containsExactly("candidateFiles", "depth", "directoryEntries",
                "fileBytes", "matches", "outputBytes");
        assertThat(listing.get("entries").valueStream().map(entry -> entry.get("path").stringValue()).toList())
                .containsExactly("a.txt", "z.txt");
        assertThat(search.get("matches").valueStream().map(match -> match.get("path").stringValue()).toList())
                .containsExactly("a.txt", "z.txt");
        assertThat(expected).contains("needle 前", "needle 后");
        assertSameBytesAcrossJvmStarts(root, expected, ReadPayloadProbe.class);
    }

    @Test
    void batchReadKeepsFailureDetailsAndRequestOrderAcrossJvmStarts() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.writeString(root.resolve("good.txt"), "原始内容");
        String expected = BatchReadPayloadProbe.run(root);
        var files = CodeJson.object(expected).get("files");
        assertThat(files.valueStream().map(item -> item.get("path").stringValue()).toList())
                .containsExactly("good.txt", "missing.txt");
        assertThat(files.get(0).get("content").stringValue()).isEqualTo("原始内容");
        assertThat(files.get(1).propertyNames()).containsExactly("path", "ok", "errorCode", "error");
        assertThat(files.get(1).get("errorCode").stringValue()).isEqualTo("code.read-rejected");
        assertSameBytesAcrossJvmStarts(root, expected, BatchReadPayloadProbe.class);
    }

    private void assertSameBytesAcrossJvmStarts(Path root, String expected, Class<?> probe) throws Exception {
        for (int i = 0; i < 2; i++) {
            Path output = temporary.resolve("child-" + i + ".jsonl");
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    probe.getName(), root.toString())
                    .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
                assertThat(child.exitValue()).isZero();
                assertThat(Files.readAllBytes(output)).containsExactly(expected.getBytes(StandardCharsets.UTF_8));
            } finally {
                child.destroyForcibly();
            }
        }
    }

    public static final class ReadPayloadProbe {
        public static void main(String[] args) throws Exception {
            System.out.write(run(Path.of(args[0])).getBytes(StandardCharsets.UTF_8));
        }

        private static String run(Path root) throws Exception {
            var tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), root.resolve(".artifacts"));
            return call(tools, "list_files", Map.of("recursive", true)).structuredJson().orElseThrow() + "\n"
                    + call(tools, "search_files", Map.of("query", "needle")).structuredJson().orElseThrow() + "\n";
        }
    }

    public static final class BatchReadPayloadProbe {
        public static void main(String[] args) throws Exception {
            System.out.write(run(Path.of(args[0])).getBytes(StandardCharsets.UTF_8));
        }

        private static String run(Path root) throws Exception {
            var tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), root.resolve(".artifacts"));
            var files = List.of(Map.of("path", "good.txt"), Map.of("path", "missing.txt"));
            return call(tools, "read_files", Map.of("files", files)).structuredJson().orElseThrow() + "\n";
        }
    }

    private static ToolResult call(List<Tool> tools, String name, Map<String, ?> arguments) {
        var tool = tools.stream().filter(t -> t.spec().name().equals(name)).findFirst().orElseThrow();
        var invocation = new ToolInvocation(RunId.of("read-run"), TurnId.of("read-turn"), ToolCallId.of("read-call"),
                name, ToolInput.json(CodeJson.write(arguments)), Map.of());
        return tool.handler().execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture().join();
    }

    private static Map<String, String> tree(Path root) throws Exception {
        Map<String, String> result = new TreeMap<>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                result.put(root.relativize(path).toString(), attributes.fileKey() + ":" + attributes.lastModifiedTime()
                        + ":" + (attributes.isRegularFile() ? Base64.getEncoder().encodeToString(Files.readAllBytes(path)) : "directory"));
            }
        }
        return result;
    }
}
