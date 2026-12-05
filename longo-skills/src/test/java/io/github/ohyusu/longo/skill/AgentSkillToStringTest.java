package io.github.ohyusu.longo.skill;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AgentSkillToStringTest {
    @Test
    void diagnosticOutputDoesNotRenderInstructionsMetadataOrPaths() {
        String secret = "CF_SECRET_SENTINEL_91F3";
        AgentSkill skill = new AgentSkill("safe-skill", "description", "1", Optional.empty(), Optional.empty(),
                Map.of("secret", secret), List.of("lookup"), secret, Path.of("/tmp", secret), "a".repeat(64));

        assertThat(skill.toString()).contains("name=safe-skill", "instructionChars=").doesNotContain(secret);
    }
}
