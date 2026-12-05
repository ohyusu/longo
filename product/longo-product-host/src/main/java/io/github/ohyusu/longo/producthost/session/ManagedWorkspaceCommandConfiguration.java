package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.code.execution.CommandTool;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Deployment-owned, already configured command mechanism. Construction starts no process. @hidden */
public record ManagedWorkspaceCommandConfiguration(CommandRunner runner, Path executionHome,
        Path executionTemporaryDirectory, boolean shellEnabled, String projectBuildSystem,
        Duration maximumDuration, Map<String, String> environment) {
    public ManagedWorkspaceCommandConfiguration {
        Objects.requireNonNull(runner); Objects.requireNonNull(projectBuildSystem);
        executionHome = absolute(executionHome); executionTemporaryDirectory = absolute(executionTemporaryDirectory);
        environment = Map.copyOf(environment);
        new CommandTool.PreparationPolicy(shellEnabled, projectBuildSystem, maximumDuration, environment,
                runner.fingerprint(), runner.configuredEvidence());
    }

    CommandTool.PreparationPolicy preparationPolicy() {
        try {
            return new CommandTool.PreparationPolicy(shellEnabled, projectBuildSystem, maximumDuration,
                    runner.effectiveEnvironment(environment), runner.fingerprint(), runner.configuredEvidence());
        } catch (java.io.IOException invalidEnvironment) {
            throw new IllegalStateException("Registered command environment is invalid for its mechanism", invalidEnvironment);
        }
    }

    private static Path absolute(Path value) {
        Objects.requireNonNull(value);
        if (!value.isAbsolute() || !value.equals(value.normalize()))
            throw new IllegalArgumentException("Registered command directories must be absolute and normalized");
        return value;
    }
    @Override public String toString() { return "ManagedWorkspaceCommandConfiguration[redacted]"; }
}
