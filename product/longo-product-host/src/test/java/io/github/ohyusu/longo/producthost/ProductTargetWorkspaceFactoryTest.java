package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.code.execution.TrustedVerifierSpec;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProductTargetWorkspaceFactoryTest {
    @TempDir Path temporary;

    @Test void originalHostMechanismRebindsOnlyTheWorkspaceAndPrivateAttemptArtifacts() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("reviewed"));
        Path target = Files.createDirectory(temporary.resolve("target"));
        var configuration = configuration(source);
        try (var original = CodeWorkspace.builder(source).artifactDirectory(temporary.resolve("original-artifacts")).build()) {
            var spec = spec(original, 1000, "argv", original.commandRunner().configuredEvidence());
            Path artifacts = configuration.sessionDirectory().resolve("original-operation/artifacts");
            try (var actual = new ProductTargetWorkspaceFactory(configuration).open(target, artifacts, spec)) {
                assertEquals(target.toRealPath(), actual.root()); assertEquals(artifacts.toRealPath(), actual.artifactDirectory());
                assertEquals(original.commandRunner().configuredEvidence(), actual.commandRunner().configuredEvidence());
                assertEquals(original.commandRunner().fingerprint(), actual.commandRunner().fingerprint());
                assertFalse(actual.shellEnabled());
            }
        }
    }

    @Test void unknownMechanismTighterTimeoutAndShellPolicyRejectBeforeCreatingAttemptArtifacts() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("reviewed")); Path target = Files.createDirectory(temporary.resolve("target"));
        var configuration = configuration(source); var factory = new ProductTargetWorkspaceFactory(configuration);
        Path artifacts = configuration.sessionDirectory().resolve("original-operation/artifacts");
        try (var original = CodeWorkspace.builder(source).artifactDirectory(temporary.resolve("original-artifacts")).build()) {
            assertThrows(IllegalStateException.class, () -> factory.open(target, artifacts, spec(original, 1000, "argv", Map.of("mechanism", "UNKNOWN"))));
            assertThrows(IllegalStateException.class, () -> factory.open(target, artifacts,
                    spec(original, configuration.commandTimeout().toMillis() + 1, "argv", original.commandRunner().configuredEvidence())));
            assertThrows(IllegalStateException.class, () -> factory.open(target, artifacts, spec(original, 1000, "shell", original.commandRunner().configuredEvidence())));
            assertFalse(Files.exists(artifacts));
        }
    }

    @Test void workspaceControlledArtifactPathCannotBecomeTheVerifierStore() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("reviewed")); Path target = Files.createDirectory(temporary.resolve("target"));
        try (var original = CodeWorkspace.builder(source).artifactDirectory(temporary.resolve("original-artifacts")).build()) {
            var factory = new ProductTargetWorkspaceFactory(configuration(source));
            Path artifacts = target.resolve("attempt-artifacts");
            assertThrows(IllegalArgumentException.class, () -> factory.open(target, artifacts,
                    spec(original, 1000, "argv", original.commandRunner().configuredEvidence())));
            assertFalse(Files.exists(artifacts));
        }
    }

    private ProductHostConfiguration configuration(Path workspace) {
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "fixture",
                "DEEPSEEK_API_KEY", "fixture-key", "LONGO_SESSION_DIRECTORY", temporary.resolve("state").toString()), workspace);
    }
    private static TrustedVerifierSpec spec(CodeWorkspace workspace, long timeout, String mode, Map<String, Object> runner)
            throws java.io.IOException {
        // Public preparation supplies a valid retained specification; these tests exercise Host policy.
        Object input = "shell".equals(mode) ? Map.of("shell", "true") : Map.of("argv", List.of("mvn", "test"));
        return io.github.ohyusu.longo.code.execution.CommandTool.prepare(workspace.paths(),
                io.github.ohyusu.longo.api.tool.ToolInput.json(
                        io.github.ohyusu.longo.code.evidence.CodeJson.write(input)),
                new io.github.ohyusu.longo.code.execution.CommandTool.PreparationPolicy(
                        true, "maven", java.time.Duration.ofMillis(timeout), Map.of(),
                        workspace.commandRunner().fingerprint(), runner));
    }
}
