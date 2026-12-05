package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CommandDigestIdentityTest {
    @TempDir Path workspace;

    @Test
    void argumentsAndEnvironmentRemainDifferentCommandFacts() throws IOException {
        TrustedVerifierSpec argument = prepare(List.of("echo", "A=value"), Map.of("Z", "tail"));
        TrustedVerifierSpec environment = prepare(List.of("echo"), Map.of("A", "value", "Z", "tail"));

        assertThat(argument.argv()).isNotEqualTo(environment.argv());
        assertThat(argument.environment()).isNotEqualTo(environment.environment());
        assertThat(argument.digest()).isNotEqualTo(environment.digest());
        assertThat(argument.originalCommandDigest()).isNotEqualTo(environment.originalCommandDigest());
    }

    @Test
    void environmentOrderDoesNotChangeIdentityOrRetainedRoundTrip() throws IOException {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("Z", "tail");
        first.put("A", "value");
        Map<String, String> second = new LinkedHashMap<>();
        second.put("A", "value");
        second.put("Z", "tail");
        TrustedVerifierSpec original = prepare(List.of("echo", "literal=value"), first);
        TrustedVerifierSpec reordered = prepare(List.of("echo", "literal=value"), second);

        assertThat(original.originalCommandDigest()).isEqualTo(reordered.originalCommandDigest());
        assertThat(original.canonicalBytes()).isEqualTo(reordered.canonicalBytes());
        assertThat(TrustedVerifierSpec.read(original.canonicalBytes())).isEqualTo(original);
    }

    private TrustedVerifierSpec prepare(List<String> argv, Map<String, String> environment) throws IOException {
        return CommandTool.prepare(WorkspacePaths.open(workspace),
                ToolInput.json(CodeJson.write(Map.of("argv", argv))),
                new CommandTool.PreparationPolicy(false, "none", Duration.ofMinutes(2),
                        environment, "test-runner", Map.of()));
    }
}
