package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceGlobBudgetTest {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings = {"list_files", "search_files"})
    void legalGlobSettlesWithinTheToolDeadline(String toolName) throws Exception {
        Path log = root.resolve("probe-output.log");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ToolProbe.class.getName(),
                toolName, root.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        boolean finished = process.waitFor(6, TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly().waitFor();
        String output = Files.readString(log, StandardCharsets.UTF_8);
        assertTrue(output.contains("TOOL_ENTERED:" + toolName), output);
        assertTrue(finished, "A legal 49-character glob must not prevent the two-second Tool deadline from settling: " + output);
        assertEquals(0, process.exitValue(), output);
        assertTrue(output.contains("TOOL_SETTLED:SUCCEEDED"), output);
    }

    public static final class ToolProbe {
        public static void main(String[] args) throws Exception {
            String toolName = args[0];
            Path root = Path.of(args[1]).toRealPath();
            Files.writeString(root.resolve("a".repeat(64) + "c"), "needle\n");
            Tool tool = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), root.resolve(".artifacts")).stream()
                    .filter(candidate -> candidate.spec().name().equals(toolName)).findFirst().orElseThrow();
            var params = new LinkedHashMap<String, Object>();
            params.put("glob", "a*".repeat(24) + "b");
            if (toolName.equals("search_files")) params.put("query", "needle");
            String json = JsonMapper.builder().build().writeValueAsString(params);
            var invocation = new ToolInvocation(RunId.of("glob-budget"), TurnId.of("turn"),
                    ToolCallId.of("call"), toolName, new ToolInput.Json(json), Map.of());
            var context = new ToolExecutionContext(Instant.now().plusSeconds(2), () -> false);
            System.out.println("TOOL_ENTERED:" + toolName);
            System.out.flush();
            var result = tool.handler().execute(invocation, context).toCompletableFuture().join();
            System.out.println("TOOL_SETTLED:" + result.outcome());
        }
    }
}
