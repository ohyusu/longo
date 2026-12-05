package io.github.ohyusu.longo.code.workspace;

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
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

class CommandCompilerFeedbackTest {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings = {"failure", "success", "short", "unrelated", "timeout"})
    void excerptsBelongOnlyToTruncatedSettledFailures(String mode) throws Exception {
        Path classes = Path.of(OutputFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> argv = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                classes.toString(), OutputFixture.class.getName(), mode);
        try (var workspace = CodeWorkspace.builder(root).artifactDirectory(root.resolve("artifacts")).build()) {
            var tool = workspace.tools().stream().filter(t -> t.spec().name().equals("run_command")).findFirst().orElseThrow();
            var input = ToolInput.json(CodeJson.write(Map.of("argv", argv, "timeoutSeconds", mode.equals("timeout") ? 3 : 25)));
            var result = tool.handler().execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"),
                    ToolCallId.of("compiler"), "run_command", input, Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(40), () -> false)).toCompletableFuture().join();
            assertThat(result.outcome()).isEqualTo(mode.equals("success") ? ToolResult.Outcome.SUCCEEDED
                    : mode.equals("timeout") ? ToolResult.Outcome.UNKNOWN : ToolResult.Outcome.KNOWN_FAILURE);
            String text = result.structuredJson().orElseGet(result::requireTextOnly);
            var evidence = CodeJson.object(text.substring(text.indexOf('{')));
            for (String stream : List.of("stdout", "stderr")) {
                var output = evidence.get(stream);
                String visible = output.get("content").stringValue();
                byte[] raw = workspace.readArtifact(output.get("artifact").stringValue(), 0, 1_048_576).bytes();
                String whole = new String(raw, StandardCharsets.UTF_8);
                assertThat(CodeDigests.sha256(raw)).isEqualTo(output.get("artifactDigest").stringValue());
                assertThat(whole).contains("before", "after");
                String diagnostic = stream.equals("stdout") ? "Main.java:[5,3]" : "Other.java:9:";
                if (mode.equals("unrelated")) {
                    assertThat(whole).contains("Main.java: informational");
                    assertThat(visible).doesNotContain("Main.java: informational");
                } else {
                    assertThat(whole).contains(diagnostic);
                    if (mode.equals("failure") || mode.equals("short")) {
                        assertThat(visible).contains(diagnostic, "相关说明").doesNotContain(root.toString(), "\uFFFD");
                    } else {
                        assertThat(visible).doesNotContain(diagnostic, "相关说明");
                    }
                }
                if (mode.equals("failure")) {
                    assertThat(visible).contains("<workspace>").doesNotContain("\u001b", "Later.java:", "SECRET_MIDDLE");
                    assertThat(visible.getBytes(StandardCharsets.UTF_8).length).isLessThan(140_000);
                }
            }
        }
    }

    public static final class OutputFixture {
        public static void main(String[] args) throws Exception {
            String mode = args[0];
            boolean large = !mode.equals("short");
            for (var stream : List.of(System.out, System.err)) {
                String padding = large ? "x".repeat(90_000) : "";
                String file = Path.of("").toAbsolutePath() + "/";
                String diagnostic = stream == System.out
                        ? "\033[31m[ERROR]\033[0m " + file + "Main.java:[5,3] 找不到符号\n[ERROR]   相关说明\n"
                        : file + "Other.java:9: エラー: シンボルを見つけられません\n    相关说明();\n    ^\n";
                if (mode.equals("unrelated")) diagnostic = "Main.java: informational\n";
                String fixture = "before\n" + padding + "\n" + diagnostic
                        + (mode.equals("unrelated") ? "" : "Later.java:11: error: example\n") + "SECRET_MIDDLE\n" + padding + "\nafter\n";
                stream.write(fixture.getBytes(StandardCharsets.UTF_8));
                stream.flush();
            }
            if (mode.equals("timeout")) Thread.sleep(60_000);
            System.exit(mode.equals("success") ? 0 : 1);
        }
    }
}
