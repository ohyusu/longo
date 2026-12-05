package io.github.ohyusu.longo.code.workspace;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.CommandTool;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class CommandStdinContractTest {
    @TempDir Path temporary;

    @Test
    void explicitEmptyStdinIsDeliveredAsEndOfInput() throws Exception {
        assertInput("", true);
    }

    @Test
    void whitespaceStdinIsDeliveredWithoutTrimming() throws Exception {
        assertInput(" \n\t\r  ", true);
    }

    @Test
    void omittedStdinStillClosesTheChildInput() throws Exception {
        assertInput("", false);
    }

    @Test
    void invalidShapesAndUtf8OverflowAreRejectedBeforeDispatch() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            for (Object invalid : List.of(42, "a".repeat(262_145), "\u4e2d".repeat(87_382))) {
                ToolResult result = invoke(workspace, Map.of("argv", command(), "stdin", invalid));
                assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome());
                assertEquals("code.command-rejected", result.errorCode());
            }
            assertTrue(workspace.productSnapshot().commands().isEmpty());
        }
    }

    @Test
    void malformedUtf16StdinCannotPrepareOrDispatchAfterSchemaAdmission() throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            Tool tool = workspace.tools().stream().filter(value -> value.spec().name().equals("run_command"))
                .findFirst().orElseThrow();
            var validator = new OfflineJsonSchemaValidator();
            var policy = new CommandTool.PreparationPolicy(
                    workspace.shellEnabled(), workspace.projectBuildSystem(), workspace.maximumCommandDuration(),
                    Map.of(), workspace.commandRunner().fingerprint(), workspace.commandRunner().configuredEvidence());
            String valid = "中文\uD83E\uDDED\r\n";
            var prepared = CommandTool.prepare(workspace.paths(),
                    ToolInput.json(CodeJson.write(Map.of("argv", command(), "stdin", valid))), policy);
            assertArrayEquals(valid.getBytes(StandardCharsets.UTF_8), prepared.stdin());

            for (String escaped : List.of("\\ud800", "\\ud801", "\\udc00")) {
                ToolInput.Json input = ToolInput.json("{\"argv\":" + CodeJson.write(command())
                        + ",\"stdin\":\"" + escaped + "\"}");
                assertTrue(validator.validateToolArguments(tool.spec(), input).valid());
                IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                        () -> CommandTool.prepare(
                                workspace.paths(), input, policy));
                assertEquals("stdin must be valid UTF-8 text", rejected.getMessage());

                ToolResult result = tool.handler().execute(new ToolInvocation(RunId.of("stdin-run"),
                                TurnId.of("stdin-turn"), ToolCallId.of("stdin-call"), tool.spec().name(), input, Map.of()),
                        new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);
                assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome());
                assertEquals("code.command-rejected", result.errorCode());
            }
            assertTrue(workspace.productSnapshot().commands().isEmpty());
            assertTrue(workspace.productSnapshot().changedFiles().isEmpty());
        }
    }

    @Test
    void validChineseAndSupplementaryStdinReachTheChildAsExactUtf8() throws Exception {
        assertInput("中文\uD83E\uDDED\r\n", true);
    }

    private void assertInput(String exact, boolean supplied) throws Exception {
        try (CodeWorkspace workspace = workspace()) {
            var arguments = new LinkedHashMap<String, Object>();
            arguments.put("argv", command());
            if (supplied) arguments.put("stdin", exact);
            ToolResult result = invoke(workspace, arguments);
            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome(), result.requireTextOnly());
            var evidence = CodeJson.object(result.structuredJson().orElseThrow());
            assertEquals(exact, evidence.get("stdout").get("content").stringValue());
            assertEquals(exact.getBytes(StandardCharsets.UTF_8).length,
                    evidence.get("stdout").get("bytes").longValue());
            assertTrue(evidence.get("stdout").get("captureComplete").booleanValue());
            assertTrue(workspace.productSnapshot().changedFiles().isEmpty());
        }
    }

    private CodeWorkspace workspace() throws Exception {
        return CodeWorkspace.builder(Files.createDirectory(temporary.resolve("workspace")))
                .artifactDirectory(temporary.resolve("artifacts")).build();
    }

    private static List<String> command() {
        return List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Echo.class.getName());
    }

    private static ToolResult invoke(CodeWorkspace workspace, Map<String, ?> arguments) throws Exception {
        Tool tool = workspace.tools().stream().filter(value -> value.spec().name().equals("run_command"))
                .findFirst().orElseThrow();
        return tool.handler().execute(new ToolInvocation(RunId.of("stdin-run"), TurnId.of("stdin-turn"),
                        ToolCallId.of("stdin-call"), tool.spec().name(), ToolInput.json(CodeJson.write(arguments)), Map.of()),
                new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
                .toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    public static final class Echo {
        public static void main(String[] ignored) throws Exception {
            System.out.write(System.in.readAllBytes());
        }
    }
}
