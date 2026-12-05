package io.github.ohyusu.longo.code.execution;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Resolves model-requested command timeouts against Host-owned project execution policy.
 */
final class CommandTimeoutPolicy {
    private static final Set<String> MAVEN_EXECUTABLES = Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd");
    private static final Set<String> GRADLE_EXECUTABLES = Set.of("gradle", "gradle.bat", "gradlew", "gradlew.bat");

    private CommandTimeoutPolicy() {
    }

    static Resolution resolve(String projectBuildSystem, List<String> command, String mode, Duration defaultTimeout,
            Duration maximumTimeout, OptionalInt requestedSeconds) {
        Objects.requireNonNull(projectBuildSystem, "projectBuildSystem");
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(defaultTimeout, "defaultTimeout");
        Objects.requireNonNull(maximumTimeout, "maximumTimeout");
        Objects.requireNonNull(requestedSeconds, "requestedSeconds");
        if (command.isEmpty() || defaultTimeout.isZero() || defaultTimeout.isNegative() || maximumTimeout.isZero()
                || maximumTimeout.isNegative()) {
            throw new IllegalArgumentException("Command and positive timeout bounds are required");
        }
        Duration requested =
                requestedSeconds.isPresent() ? Duration.ofSeconds(requestedSeconds.getAsInt()) : defaultTimeout;
        if (projectBuildTool(projectBuildSystem, command, mode)) {
            return new Resolution(requested, maximumTimeout, "HOST_BUILD_TOOL_MAXIMUM");
        }
        if (requested.compareTo(maximumTimeout) > 0) {
            return new Resolution(requested, maximumTimeout, "HOST_MAXIMUM_CAP");
        }
        return new Resolution(requested, requested, requestedSeconds.isPresent() ? "MODEL_REQUEST" : "TOOL_DEFAULT");
    }

    private static boolean projectBuildTool(String projectBuildSystem, List<String> command, String mode) {
        if (!mode.equals("argv")) {
            return false;
        }
        String executable = Path.of(command.get(0)).getFileName().toString().toLowerCase(Locale.ROOT);
        return switch (projectBuildSystem) {
            case "maven" -> MAVEN_EXECUTABLES.contains(executable);
            case "gradle" -> GRADLE_EXECUTABLES.contains(executable);
            case "mixed" -> MAVEN_EXECUTABLES.contains(executable) || GRADLE_EXECUTABLES.contains(executable);
            default -> false;
        };
    }

    record Resolution(Duration requested, Duration effective, String source) {
        Resolution {
            Objects.requireNonNull(requested, "requested");
            Objects.requireNonNull(effective, "effective");
            Objects.requireNonNull(source, "source");
        }
    }
}
