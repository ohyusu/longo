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
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class WorkspaceBlankLineWindowTest {
    @TempDir Path temporary;

    @Test
    void anEmptyFirstLineAdvancesBothPublicReadersToTheNextLine() throws Exception {
        for (String separator : new String[] {"\n", "\r\n", "\u2028"}) {
            Path root = fixture(separator + "next" + separator);
            int end = verify(root, 1, 1, 64, 1, 1, 3, "", true);
            verify(root, end + 1, 1, 64, 2, 2, 3, "next", true);
        }
    }

    @Test
    void aFinalEmptyLineIsStillRepresentedByThePage() throws Exception {
        Path root = fixture("first\nnext\n");
        verify(root, 3, 1, 64, 3, 3, 3, "", true);
    }

    @Test
    void anEmptyFileDoesNotInventASourceLine() throws Exception {
        verify(fixture(""), 1, 1, 64, 1, 0, 0, "", false);
    }

    @Test
    void aPagePastTheLastLineRemainsEmpty() throws Exception {
        verify(fixture("first\nnext"), 5, 1, 64, 3, 2, 2, "", true);
    }

    @Test
    void aByteBudgetTooSmallForTheFirstCodePointDoesNotClaimALine() throws Exception {
        verify(fixture("中\nnext"), 1, 2, 1, 1, 0, 2, "", true);
    }

    private Path fixture(String content) throws Exception {
        Path root = Files.createTempDirectory(temporary, "workspace-");
        Files.writeString(root.resolve("text.txt"), content);
        return root;
    }

    private int verify(Path root, int requestedStart, int maxLines, int maxBytes,
            int expectedStart, int expectedEnd, int totalLines, String content, boolean truncated) throws Exception {
        var preview = WorkspaceReferenceService.open(root).openFile("text.txt", requestedStart, maxLines, maxBytes);
        assertEquals(expectedStart, preview.startLine());
        assertEquals(expectedEnd, preview.endLine(),
                "Product preview must count an observed empty line as a represented source line");
        assertEquals(totalLines, preview.totalLines());
        assertEquals(content, preview.content());
        assertEquals(truncated, preview.truncated());

        try (CodeWorkspace workspace = CodeWorkspace.builder(root)
                .artifactDirectory(temporary.resolve(root.getFileName() + "-artifacts")).build()) {
            Tool tool = workspace.tools().stream().filter(value -> value.spec().name().equals("read_file"))
                    .findFirst().orElseThrow();
            ToolResult result = tool.handler().execute(
                    new ToolInvocation(RunId.of("read-run"), TurnId.of("read-turn"),
                            ToolCallId.of("read-call"), tool.spec().name(),
                            ToolInput.json(CodeJson.write(Map.of("path", "text.txt", "startLine", requestedStart,
                                    "maxLines", maxLines, "maxBytes", maxBytes))), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(5), () -> false))
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome(), result.requireTextOnly());
            var facts = CodeJson.object(result.structuredJson().orElseThrow());
            assertEquals(expectedStart, facts.get("startLine").intValue());
            assertEquals(expectedEnd, facts.get("endLine").intValue(),
                    "The next read_file page must advance past an observed empty line");
            assertEquals(totalLines, facts.get("totalLines").intValue());
            assertEquals(content, facts.get("content").stringValue());
            assertEquals(truncated, facts.get("truncated").booleanValue());
            assertFalse(facts.get("partialEndLine").booleanValue());
            assertEquals(preview.sha256(), facts.get("sha256").stringValue());
            return facts.get("endLine").intValue();
        }
    }
}
