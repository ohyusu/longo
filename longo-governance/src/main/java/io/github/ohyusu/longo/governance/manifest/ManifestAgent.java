package io.github.ohyusu.longo.governance.manifest;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests.ToolIdentity;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Portable contract of one admitted agent.
 */
public record ManifestAgent(AgentId agentId, String version, String instructionsDigest, String modelId,
        String modelCapabilitiesDigest, String modelOptionsDigest, Optional<String> outputSchemaDigest,
        List<ManifestTool> tools, String contractDigest) {
    /**
     * Validates the portable contract and its canonical digest.
     *
     * @param agentId admitted agent identity
     * @param version admitted agent version
     * @param instructionsDigest digest of exact agent instructions
     * @param modelId admitted provider/model identity
     * @param modelCapabilitiesDigest digest of Harness-neutral model capabilities
     * @param modelOptionsDigest digest of exact provider-specific model options
     * @param outputSchemaDigest optional final-output contract digest
     * @param tools sorted admitted tool contracts
     * @param contractDigest digest of the complete agent contract
     */
    public ManifestAgent {
        agentId = Objects.requireNonNull(agentId, "agentId");
        version = ApiValues.requireText(version, "version", 128);
        AgentDefinitionDigests.requireSha256(instructionsDigest, "instructionsDigest");
        modelId = ApiValues.requireText(modelId, "modelId", 256);
        AgentDefinitionDigests.requireSha256(modelCapabilitiesDigest, "modelCapabilitiesDigest");
        AgentDefinitionDigests.requireSha256(modelOptionsDigest, "modelOptionsDigest");
        outputSchemaDigest = Objects.requireNonNull(outputSchemaDigest, "outputSchemaDigest");
        outputSchemaDigest.ifPresent(value -> AgentDefinitionDigests.requireSha256(value, "outputSchemaDigest"));
        tools = List.copyOf(tools);
        Set<String> names = new HashSet<>();
        for (ManifestTool tool : tools) {
            if (!names.add(tool.name())) {
                throw new IllegalArgumentException("Duplicate manifest tool: " + tool.name());
            }
        }
        AgentDefinitionDigests.requireSha256(contractDigest, "contractDigest");
        String expected = computeDigest(agentId, version, instructionsDigest, modelId, modelCapabilitiesDigest,
                modelOptionsDigest, outputSchemaDigest, tools);
        if (!expected.equals(contractDigest)) {
            throw new IllegalArgumentException("contractDigest does not match ManifestAgent content");
        }
    }

    /**
     * @param agent authoritative executable definition
     * @return its sorted portable manifest projection
     */
    public static ManifestAgent from(Agent agent) {
        List<ManifestTool> tools =
                agent
            .tools()
            .stream()
            .map(ManifestTool::from)
            .sorted(Comparator.comparing(ManifestTool::name))
            .toList();
        String instructionsDigest = AgentDefinitionDigests.text(agent.instructions());
        String modelCapabilitiesDigest = AgentDefinitionDigests.modelCapabilities(agent.modelCapabilities());
        String modelOptionsDigest = AgentDefinitionDigests.canonical(agent.modelOptions());
        Optional<String> outputSchemaDigest = agent.outputSchema().map(AgentDefinitionDigests::outputSchema);
        return new ManifestAgent(agent.id(), agent.version(), instructionsDigest, agent.modelId(),
                modelCapabilitiesDigest, modelOptionsDigest, outputSchemaDigest, tools,
                AgentDefinitionDigests.agent(agent));
    }

    /**
     * @param name exact tool name
     * @return admitted tool contract, if present
     */
    public Optional<ManifestTool> findTool(String name) {
        return tools
            .stream()
            .filter(tool -> tool.name().equals(name))
            .findFirst();
    }

    static String computeDigest(AgentId agentId, String version, String instructionsDigest, String modelId,
            String modelCapabilitiesDigest, String modelOptionsDigest, Optional<String> outputSchemaDigest,
            List<ManifestTool> tools) {
        List<ToolIdentity> toolIdentities =
                tools
            .stream()
            .map(tool -> new ToolIdentity(tool.name(), tool.contractDigest()))
            .toList();
        return AgentDefinitionDigests.agentIdentity(agentId)
                .version(version)
                .instructionsDigest(instructionsDigest)
                .modelId(modelId)
                .modelCapabilitiesDigest(modelCapabilitiesDigest)
                .modelOptionsDigest(modelOptionsDigest)
                .outputSchemaDigest(outputSchemaDigest)
                .tools(toolIdentities)
                .digest();
    }
}
