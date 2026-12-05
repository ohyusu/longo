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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class JavacVerificationModeTest {
    @TempDir Path temporary;

    @Test
    void printingDeclarationsCannotCertifySourceCompilation() throws Exception {
        verify(List.of("-Xprint"), false);
    }

    @Test
    void annotationProcessingOnlyCannotCertifySourceCompilation() throws Exception {
        verify(List.of("-proc:only"), false);
    }

    @Test
    void ordinaryCompilationStillProducesCurrentVerification() throws Exception {
        verify(List.of(), true);
    }

    @Test
    void disablingAnnotationProcessingStillCompilesSources() throws Exception {
        verify(List.of("-proc:none"), true);
    }

    @Test
    void laterProcessingOptionCanRestoreActualCompilation() throws Exception {
        verify(List.of("-proc:only", "-proc:none"), true);
    }

    private void verify(List<String> options, boolean compilation) throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path classes = Files.createDirectory(temporary.resolve("classes"));
        String body = compilation ? "return 1;" : "return \"not-an-int\";";
        Files.writeString(root.resolve("Subject.java"), "class Subject { static int value() { " + body + " } }\n");
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "javac").toString());
        command.addAll(List.of("--release", "17", "-d", classes.toString()));
        command.addAll(options);
        command.add("Subject.java");

        try (CodeWorkspace workspace = CodeWorkspace.builder(root)
                .artifactDirectory(temporary.resolve("artifacts")).build()) {
            Tool tool = workspace.tools().stream().filter(value -> value.spec().name().equals("run_command"))
                    .findFirst().orElseThrow();
            ToolResult result = tool.handler().execute(
                    new ToolInvocation(RunId.of("javac-run"), TurnId.of("javac-turn"),
                            ToolCallId.of("javac-call"), tool.spec().name(),
                            ToolInput.json(CodeJson.write(Map.of("argv", command))), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);

            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome(), result.requireTextOnly());
            var facts = CodeJson.object(result.structuredJson().orElseThrow());
            assertEquals(0, facts.get("exitCode").intValue());
            assertEquals(compilation, Files.exists(classes.resolve("Subject.class")),
                    "The real compiler must establish whether this mode generated code");
            assertEquals(compilation, facts.get("verification").get("accepted").booleanValue(),
                    "A zero exit code does not establish compilation in a non-compiling mode");
            var snapshot = workspace.productSnapshot();
            assertEquals(compilation ? "CURRENT" : "NONE", snapshot.verificationRelation());
            assertEquals(compilation ? "JAVA_COMPILE" : "NONE", snapshot.verifiedKind());
            assertEquals(1, snapshot.commands().size());
            assertEquals(compilation,
                    ((Map<?, ?>) snapshot.commands().get(0).get("verification")).get("accepted"));
        }
    }
}
