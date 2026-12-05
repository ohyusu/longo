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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorkspaceGlobBasenameContractTest {
    @TempDir Path temporary;

    @ParameterizedTest
    @MethodSource("escapedNames")
    void escapedBasenamesMatchTheSameRealNameAtEveryDepth(String toolName, String glob, String filename)
            throws Exception {
        assumeTrue(temporary.getFileSystem().getSeparator().equals("/"), "POSIX filename domain");
        List<String> paths = paths(toolName, glob, filename);

        // The root match proves that the public Tool accepted the escaped glob and exact filename.
        assertThat(paths).contains(filename);
        assertThat(paths).containsExactlyInAnyOrder(filename, "nested/" + filename);
    }

    static Stream<Arguments> escapedNames() {
        return Stream.of(
                Arguments.of("list_files", "a\\*.txt", "a*.txt"),
                Arguments.of("search_files", "a\\*.txt", "a*.txt"),
                Arguments.of("list_files", "literal\\\\name.txt", "literal\\name.txt"),
                Arguments.of("search_files", "literal\\\\name.txt", "literal\\name.txt"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"list_files", "search_files"})
    void ordinaryBasenamesKeepTheirDocumentedRecursiveMeaning(String toolName) throws Exception {
        assertThat(paths(toolName, "plain.txt", "plain.txt"))
                .containsExactlyInAnyOrder("plain.txt", "nested/plain.txt");
    }

    private List<String> paths(String toolName, String glob, String filename) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path nested = Files.createDirectory(root.resolve("nested"));
        Files.writeString(root.resolve(filename), "needle\n");
        Files.writeString(nested.resolve(filename), "needle\n");
        Tool tool = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), temporary.resolve("artifacts")).stream()
                .filter(candidate -> candidate.spec().name().equals(toolName)).findFirst().orElseThrow();
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("glob", glob);
        if (toolName.equals("list_files")) {
            arguments.put("recursive", true);
            arguments.put("kind", "FILES");
        } else {
            arguments.put("query", "needle");
        }
        ToolInvocation invocation = new ToolInvocation(RunId.of("escaped-basename-run"), TurnId.of("turn"),
                ToolCallId.of("call"), toolName, ToolInput.json(CodeJson.write(arguments)), Map.of());
        ToolResult result = tool.handler()
                .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
                .toCompletableFuture().join();
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        JsonNode output = CodeJson.object(result.structuredJson().orElseThrow());
        assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
        assertThat(output.get("timeout").booleanValue()).isFalse();
        return java.util.stream.StreamSupport
                .stream(output.get(toolName.equals("list_files") ? "entries" : "matches").spliterator(), false)
                .map(entry -> entry.get("path").stringValue()).toList();
    }
}
