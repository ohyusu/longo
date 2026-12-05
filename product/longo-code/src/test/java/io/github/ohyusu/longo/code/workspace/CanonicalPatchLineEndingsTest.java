package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class CanonicalPatchLineEndingsTest {
    @TempDir
    Path root;

    @ParameterizedTest(name = "{0}")
    @MethodSource("edits")
    void retainsUnchangedBytesThroughTheNativePatchTransaction(String scenario, String original, String chunks,
            String expected) throws Exception {
        Path source = root.resolve("source.txt");
        Files.write(source, original.getBytes(StandardCharsets.UTF_8));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build()) {
            ToolResult result = patch(workspace, "*** Update File: source.txt\n" + chunks);

            assertThat(result.outcome()).as(result.requireTextOnly()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readAllBytes(source)).as(scenario).containsExactly(expected.getBytes(
                    StandardCharsets.UTF_8));
            var change = CodeJson.object(result.structuredJson().orElseThrow()).path("changes").get(0);
            assertThat(change.path("oldSha256").stringValue())
                .isEqualTo(CodeDigests.sha256(original.getBytes(StandardCharsets.UTF_8)));
            assertThat(change.path("newSha256").stringValue())
                .isEqualTo(CodeDigests.sha256(expected.getBytes(StandardCharsets.UTF_8)));
            assertThat(workspace.evidenceJson()).contains("source.txt");
        }
    }

    @Test
    void movingAnEditedFileUsesTheSameExactContent() throws Exception {
        Path source = root.resolve("before.txt");
        Path destination = root.resolve("after.txt");
        Files.writeString(source, "first\r\nold\nlast");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result =
                    patch(workspace,
                            "*** Update File: before.txt\n*** Move to: after.txt\n@@\n first\n-old\n+new\n last\n");
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(source).doesNotExist();
            assertThat(Files.readAllBytes(destination)).containsExactly("first\r\nnew\nlast"
                .getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void aLaterAmbiguousChunkCannotPartiallyApplyAnEarlierFile() throws Exception {
        String original = "first\r\nold\nlast";
        Files.writeString(root.resolve("first.txt"), original);
        Files.writeString(root.resolve("second.txt"), "duplicate\r\nduplicate\r\n");
        try (CodeWorkspace workspace = workspace()) {
            ToolResult result = patch(workspace,
                    "*** Update File: first.txt\n@@\n first\n-old\n+new\n last\n"
                    + "*** Update File: second.txt\n@@\n-duplicate\n+changed\n");
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(Files.readString(root.resolve("first.txt"))).isEqualTo(original);
            assertThat(Files.readString(root.resolve("second.txt"))).isEqualTo("duplicate\r\nduplicate\r\n");
            assertThat(workspace.evidenceJson()).doesNotContain("first.txt", "second.txt");
        }
    }

    @Test
    void malformedFreeformReplacementCannotCommitAnEarlierValidFile() throws Exception {
        Files.writeString(root.resolve("source.txt"), "before\n");
        try (CodeWorkspace workspace = workspace()) {
            for (char unit : new char[] {(char) 0xd800, (char) 0xdfff}) {
                ToolResult result = patch(workspace,
                        "*** Add File: first.txt\n+valid\n*** Update File: source.txt\n@@\n-before\n+" + unit + "\n");
                assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
                assertThat(Files.readString(root.resolve("source.txt"))).isEqualTo("before\n");
                assertThat(root.resolve("first.txt")).doesNotExist();
                try (var paths = Files.list(root)) {
                    assertThat(paths.noneMatch(path -> path.getFileName().toString().startsWith(".longo-patch-"))).isTrue();
                }
            }
        }
    }

    private CodeWorkspace workspace() throws Exception {
        return CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve(".artifacts"))
            .editingProtocol(CodeEditingProtocol.LARK_APPLY_PATCH)
            .build();
    }

    private static ToolResult patch(CodeWorkspace workspace, String actions) {
        Tool tool = workspace
            .tools()
            .stream()
            .filter(candidate -> candidate.spec().name().equals("apply_patch"))
            .findFirst()
            .orElseThrow();
        ToolInvocation invocation = new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("patch"),
                tool.spec().name(), ToolInput.freeForm("*** Begin Patch\n" + actions + "*** End Patch\n"), Map.of());
        return tool
            .handler()
            .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
            .toCompletableFuture()
            .join();
    }

    static Stream<Arguments> edits() {
        String mixed = "before\r\nold\nmiddle\r\nremove\rtail";
        String insertion = "start\r\nend\n";
        String unicode = "\uFEFFbefore\u2028old\nend\u2029";
        return Stream.of(Arguments.of("mixed context lines survive replacement", mixed,
                        "@@\n before\n-old\n+changed\n middle\n-remove\n+new\n tail\n",
                        "before\r\nchanged\nmiddle\r\nnew\rtail"),
                Arguments.of("deleting an unterminated last line retains the previous terminator", "keep\r\nremove",
                        "@@\n keep\n-remove\n*** End of File\n", "keep\r\n"),
                Arguments.of("inserted lines use the adjacent style without rewriting either context", insertion,
                        "@@\n start\n+inserted\n end\n", "start\r\ninserted\r\nend\n"),
                Arguments.of("appending after an unterminated context preserves the document style", "head\r\nlast",
                        "@@\n last\n+added\n*** End of File\n", "head\r\nlast\r\nadded"),
                Arguments.of("an unterminated replacement inherits the adjacent style", "head\r\nlast",
                        "@@\n-last\n+first\n+second\n*** End of File\n", "head\r\nfirst\r\nsecond"),
                Arguments.of("a skip anchor preserves all skipped and ordinary context bytes",
                        "anchor\r\nunrelated\nbefore\r\nold\nend", "@@ anchor\n before\n-old\n+new\n end\n",
                        "anchor\r\nunrelated\nbefore\r\nnew\nend"),
                Arguments.of("separate hunks retain their own line styles",
                        "first\r\nold\nspacer\r\nsecond\rremove\r\nlast\n",
                        "@@\n first\n-old\n+new\n@@\n second\n-remove\n+changed\n last\n",
                        "first\r\nnew\nspacer\r\nsecond\rchanged\r\nlast\n"),
                Arguments.of("BOM and Unicode context separators remain byte exact", unicode,
                        "@@\n before\n-old\n+new\n end\n", "\uFEFFbefore\u2028new\nend\u2029"));
    }
}
