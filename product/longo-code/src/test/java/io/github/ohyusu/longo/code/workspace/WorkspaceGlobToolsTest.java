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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceGlobToolsTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"list", "search-directory", "search-file"})
    void adversarialGlobsCompleteThroughPublicTools(String operation) throws Exception {
        Path output = temporary.resolve("probe.log");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, Probe.class.getName(), temporary.resolve("workspace").toString(), operation)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        boolean completed;
        try {
            completed = child.waitFor(5, TimeUnit.SECONDS);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertThat(child.waitFor(5, TimeUnit.SECONDS)).as("probe process terminated").isTrue();
            }
        }
        String log = Files.readString(output);
        assertThat(log).as("probe reached the real public Tool").contains("MATCHING " + operation);
        assertThat(completed).as("bounded process for %s: %s", operation, log).isTrue();
        assertThat(child.exitValue()).as(log).isZero();
        assertThat(log).contains("COMPLETED " + operation);
    }

    @Test
    void listAndSearchPreserveRootBasenameDirectoryAndAlternativeSemantics() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        for (String path : List.of("Root.java", "src/App.java", "src/Test.kt", "src/nested/Deep.java", "note.txt")) {
            Path file = root.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "needle");
        }
        List<Tool> tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), temporary.resolve("artifacts"));
        Map<String, List<String>> cases = Map.of(
                "*.java", List.of("Root.java", "src/App.java", "src/nested/Deep.java"),
                "**/*.java", List.of("Root.java", "src/App.java", "src/nested/Deep.java"),
                "src/*.{java,kt}", List.of("src/App.java", "src/Test.kt"),
                "src/[AT]*.{java,kt}", List.of("src/App.java", "src/Test.kt"),
                "src/[!T]*.*", List.of("src/App.java"),
                "src/**", List.of("src/App.java", "src/Test.kt", "src/nested/Deep.java"),
                "**/Deep.java", List.of("src/nested/Deep.java"));
        for (var entry : cases.entrySet()) {
            assertThat(paths(call(tools, "list_files",
                    Map.of("glob", entry.getKey(), "recursive", true, "kind", "FILES")), "entries"))
                    .as("list %s", entry.getKey()).containsExactlyElementsOf(entry.getValue());
            assertThat(paths(call(tools, "search_files",
                    Map.of("glob", entry.getKey(), "query", "needle")), "matches"))
                    .as("search %s", entry.getKey()).containsExactlyElementsOf(entry.getValue());
        }
        assertThat(paths(call(tools, "list_files",
                Map.of("path", "src", "glob", "*.java", "recursive", true, "kind", "FILES")), "entries"))
                .containsExactly("src/App.java", "src/nested/Deep.java");
        assertThat(paths(call(tools, "list_files",
                Map.of("glob", "src", "recursive", true, "kind", "DIRECTORIES")), "entries"))
                .containsExactly("src");
        assertThat(paths(call(tools, "search_files",
                Map.of("path", "src/App.java", "glob", "*.java", "query", "needle")), "matches"))
                .containsExactly("src/App.java");
    }

    @Test
    void malformedGlobsAreRejectedAtBothPublicBoundaries() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.writeString(root.resolve("a"), "needle");
        List<Tool> tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), temporary.resolve("artifacts"));
        for (String glob : List.of("[]", "[!]", "[z-a]", "[a/b]", "[a", "{a,{b,c}}", "{a", "abc\\", "a".repeat(1_025))) {
            ToolResult listed = call(tools, "list_files", Map.of("glob", glob));
            ToolResult searched = call(tools, "search_files", Map.of("glob", glob, "query", "needle"));
            assertThat(listed.errorCode()).as("list %s", glob).isEqualTo("code.list-rejected");
            assertThat(searched.errorCode()).as("search %s", glob).isEqualTo("code.search-rejected");
        }
    }

    private static List<String> paths(ToolResult result, String field) {
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        JsonNode output = CodeJson.object(result.structuredJson().orElseThrow());
        assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
        assertThat(output.get("timeout").booleanValue()).isFalse();
        return java.util.stream.StreamSupport.stream(output.get(field).spliterator(), false)
                .map(item -> item.get("path").stringValue()).toList();
    }

    private static ToolResult call(List<Tool> tools, String name, Map<String, ?> input) {
        Tool tool = tools.stream().filter(item -> item.spec().name().equals(name)).findFirst().orElseThrow();
        ToolInvocation invocation = new ToolInvocation(RunId.of("glob-run"), TurnId.of("glob-turn"),
                ToolCallId.of("glob-call"), name, ToolInput.json(CodeJson.write(input)), Map.of());
        return tool.handler().execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture().join();
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            Path root = Files.createDirectory(Path.of(args[0]));
            String operation = args[1];
            String name = "a".repeat(64);
            Files.writeString(root.resolve(name), "needle");
            List<Tool> tools = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), root.resolve("artifacts"));
            System.out.println("MATCHING " + operation);
            for (String glob : List.of("*a".repeat(8) + "b", "{a,aa}".repeat(32) + "b", "*a".repeat(511) + "bc")) {
                Map<String, ?> input = switch (operation) {
                    case "list" -> Map.of("glob", glob, "recursive", true, "kind", "FILES");
                    case "search-directory" -> Map.of("glob", glob, "query", "needle");
                    case "search-file" -> Map.of("glob", glob, "query", "needle", "path", name);
                    default -> throw new IllegalArgumentException(operation);
                };
                List<String> matches = paths(call(tools, operation.equals("list") ? "list_files" : "search_files", input),
                        operation.equals("list") ? "entries" : "matches");
                if (!matches.isEmpty()) throw new AssertionError("negative glob matched: " + matches);
            }
            System.out.println("COMPLETED " + operation);
        }
    }
}
