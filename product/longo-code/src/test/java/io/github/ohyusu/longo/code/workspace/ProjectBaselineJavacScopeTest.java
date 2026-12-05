package io.github.ohyusu.longo.code.workspace;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class ProjectBaselineJavacScopeTest {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings = {"-classpath", "--class-path", "-sourcepath", "--source-path"})
    void optionFileIsNotCertifiedAsCompiledSource(String option) throws Exception {
        Path source = root.resolve("Actual.java");
        Path uncompiled = root.resolve("Untested.java");
        Path output = Files.createDirectory(root.resolve("classes"));
        Files.writeString(source, "class Actual {}\n");
        Files.writeString(uncompiled, "class Untested { invalid syntax! }\n");
        List<String> command = List.of("javac", option, uncompiled.toString(),
                "-d", output.toString(), source.toString());
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "The regression requires the actual JDK compiler");
        var diagnostics = new ByteArrayOutputStream();
        int status = compiler.run(null, diagnostics, diagnostics, command.subList(1, command.size()).toArray(String[]::new));
        assertEquals(0, status, diagnostics.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(output.resolve("Actual.class")));
        assertFalse(Files.exists(output.resolve("Untested.class")));

        var candidate = ProjectBaseline.classifyVerification("unknown", root, root, command, "argv");
        assertTrue(candidate.qualified());
        assertEquals("JAVA_COMPILE", candidate.kind());
        assertEquals(List.of("Actual.java"), candidate.scopePaths(),
                "An option value must not cover a modified Java file that javac never compiled");
    }
}
