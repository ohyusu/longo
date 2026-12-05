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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceSingleFileIgnoreContextTest {
    @TempDir Path temporary;

    @Test
    void anExplicitRegularFileDoesNotInventAnUnreadableChildIgnoreFile() throws Exception {
        JsonNode output = search(null);

        assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
        assertThat(output.get("ignore").get("coverage").stringValue()).isEqualTo("COMPLETE");
        assertThat(output.get("ignore").get("reasons").isEmpty()).isTrue();
        assertThat(output.get("ignore").get("disabledForExplicitRoot").booleanValue()).isFalse();
    }

    @Test
    void anExplicitIgnoredFileRemainsReadableWithItsOriginalBypassFact() throws Exception {
        JsonNode output = search("leaf.txt\n".getBytes(StandardCharsets.UTF_8));

        assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
        assertThat(output.get("ignore").get("disabledForExplicitRoot").booleanValue()).isTrue();
        assertThat(output.get("ignore").get("filesLoaded").intValue()).isEqualTo(1);
    }

    @Test
    void directoryOnlyRulesDoNotMisclassifyARegularFileAsAnIgnoredDirectory() throws Exception {
        JsonNode output = search("leaf.txt/\n".getBytes(StandardCharsets.UTF_8));

        assertThat(output.get("ignore").get("disabledForExplicitRoot").booleanValue())
                .as("directory-only rules do not match the explicitly requested regular file").isFalse();
        assertThat(output.get("coverage").stringValue()).isEqualTo("COMPLETE");
    }

    @Test
    void aRealInvalidUtf8IgnoreFileStillMakesCoveragePartial() throws Exception {
        JsonNode output = search(new byte[] {(byte) 0xc3, 0x28});

        assertThat(output.get("coverage").stringValue()).isEqualTo("PARTIAL");
        assertThat(output.get("ignore").get("coverage").stringValue()).isEqualTo("PARTIAL");
        assertThat(java.util.stream.StreamSupport.stream(output.get("ignore").get("reasons").spliterator(), false)
                .map(JsonNode::stringValue).toList()).contains("IGNORE_FILE_INVALID_UTF8");
    }

    private JsonNode search(byte[] ignoreBytes) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.writeString(root.resolve("leaf.txt"), "needle\n");
        if (ignoreBytes != null) Files.write(root.resolve(".gitignore"), ignoreBytes);
        Tool tool = WorkspaceTools.readOnlyTools(WorkspacePaths.open(root), temporary.resolve("artifacts")).stream()
                .filter(candidate -> candidate.spec().name().equals("search_files")).findFirst().orElseThrow();
        var invocation = new ToolInvocation(RunId.of("single-file-ignore-run"), TurnId.of("turn"),
                ToolCallId.of("call"), "search_files",
                ToolInput.json(CodeJson.write(Map.of("path", "leaf.txt", "query", "needle"))), Map.of());
        var result = tool.handler()
                .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
                .toCompletableFuture().join();
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        JsonNode output = CodeJson.object(result.structuredJson().orElseThrow());
        assertThat(output.get("timeout").booleanValue()).isFalse();
        assertThat(java.util.stream.StreamSupport.stream(output.get("matches").spliterator(), false)
                .map(match -> match.get("path").stringValue()).toList()).containsExactly("leaf.txt");
        return output;
    }
}
