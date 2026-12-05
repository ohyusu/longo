package io.github.ohyusu.longo.api.identity;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentIdentityBuilderTest {
    private static final AgentId AGENT = AgentId.of("agent");
    private static final String INSTRUCTIONS = "a".repeat(64);
    private static final String CAPABILITIES = "b".repeat(64);
    private static final String OPTIONS = "c".repeat(64);

    @Test
    void namedFieldsProduceTheExistingCanonicalIdentity() {
        var tools = new ArrayList<>(List.of(new AgentDefinitionDigests.ToolIdentity("z", "e".repeat(64)),
                new AgentDefinitionDigests.ToolIdentity("a", "d".repeat(64))));
        String expected = AgentDefinitionDigests.agent(AGENT.value(), "1", INSTRUCTIONS, "model",
                CAPABILITIES, OPTIONS, Optional.empty(), tools);
        var builder = base().outputSchemaDigest(Optional.empty()).tools(tools);
        tools.clear();
        assertThat(builder.digest()).isEqualTo(expected);
        assertThat(builder.modelOptionsDigest(CAPABILITIES).modelCapabilitiesDigest(OPTIONS).digest())
                .isNotEqualTo(expected);
    }

    @Test
    void absentOptionalFieldsAndEmptyToolsMustBeExplicit() {
        assertThatThrownBy(() -> base().tools(List.of()).digest()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> base().outputSchemaDigest(Optional.empty()).digest())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> base().instructionsDigest("wrong")).isInstanceOf(IllegalArgumentException.class);
    }

    private static AgentDefinitionDigests.AgentIdentityBuilder base() {
        return AgentDefinitionDigests.agentIdentity(AGENT).version("1").instructionsDigest(INSTRUCTIONS)
                .modelId("model").modelCapabilitiesDigest(CAPABILITIES).modelOptionsDigest(OPTIONS);
    }
}
