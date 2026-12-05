package io.github.ohyusu.longo.code.execution;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;
import static org.assertj.core.api.Assertions.assertThat;

class CommandTimeoutPolicyTest {
    @Test
    void hostOwnsBuildToolRuntimeBudget() {
        CommandTimeoutPolicy.Resolution resolution = CommandTimeoutPolicy.resolve("maven",
                List.of("/workspace/mvn", "-pl", "module", "test"), "argv", Duration.ofMinutes(2),
                Duration.ofMinutes(10), OptionalInt.of(120));

        assertThat(resolution)
            .isEqualTo(
                    new CommandTimeoutPolicy.Resolution(Duration.ofMinutes(2), Duration.ofMinutes(10),
                            "HOST_BUILD_TOOL_MAXIMUM"));
    }

    @Test
    void hostCapsOrdinaryCommandsWithoutInventingABuildFloor() {
        assertThat(CommandTimeoutPolicy.resolve("maven", List.of("java", "Probe"), "argv", Duration.ofMinutes(2),
                Duration.ofMinutes(10), OptionalInt.of(30)))
            .isEqualTo(
                    new CommandTimeoutPolicy.Resolution(Duration.ofSeconds(30), Duration.ofSeconds(30), "MODEL_REQUEST"));
        assertThat(CommandTimeoutPolicy.resolve("unknown", List.of("tool"), "argv", Duration.ofMinutes(2),
                Duration.ofMinutes(10), OptionalInt.of(3_600)))
            .isEqualTo(
                    new CommandTimeoutPolicy.Resolution(Duration.ofHours(1), Duration.ofMinutes(10), "HOST_MAXIMUM_CAP"));
    }

    @Test
    void shellTextCannotMasqueradeAsARecognizedBuildTool() {
        assertThat(CommandTimeoutPolicy.resolve("gradle", List.of("/bin/sh", "-lc", "./gradlew test"), "shell",
                Duration.ofMinutes(2), Duration.ofMinutes(10), OptionalInt.empty()))
            .isEqualTo(
                    new CommandTimeoutPolicy.Resolution(Duration.ofMinutes(2), Duration.ofMinutes(2), "TOOL_DEFAULT"));
    }
}
