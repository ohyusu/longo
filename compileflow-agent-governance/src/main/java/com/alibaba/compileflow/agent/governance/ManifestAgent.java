package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.AgentId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Portable contract of one admitted agent agent. */
public record ManifestAgent(
        AgentId agentId,
        String version,
        String instructionsDigest,
        String modelId,
        Optional<String> outputSchemaDigest,
        List<ManifestTool> tools,
        String contractDigest) {

    public ManifestAgent {
        agentId = Objects.requireNonNull(agentId, "agentId");
        version = AgentApiValues.requireText(version, "version", 128);
        CanonicalDigests.requireSha256(
                instructionsDigest, "instructionsDigest");
        modelId = AgentApiValues.requireText(modelId, "modelId", 256);
        outputSchemaDigest = Objects.requireNonNull(
                outputSchemaDigest, "outputSchemaDigest");
        outputSchemaDigest.ifPresent(value ->
                CanonicalDigests.requireSha256(value, "outputSchemaDigest"));
        tools = List.copyOf(tools);
        Set<String> names = new HashSet<>();
        for (ManifestTool tool : tools) {
            if (!names.add(tool.name())) {
                throw new IllegalArgumentException(
                        "Duplicate manifest tool: " + tool.name());
            }
        }
        CanonicalDigests.requireSha256(contractDigest, "contractDigest");
        String expected = computeDigest(
                agentId, version, instructionsDigest, modelId,
                outputSchemaDigest, tools);
        if (!expected.equals(contractDigest)) {
            throw new IllegalArgumentException(
                    "contractDigest does not match ManifestAgent content");
        }
    }

    public static ManifestAgent from(Agent agent) {
        List<ManifestTool> tools = agent.tools().stream()
                .map(tool -> ManifestTool.from(tool.spec()))
                .sorted(Comparator.comparing(ManifestTool::name))
                .toList();
        String instructionsDigest = CanonicalDigests.sha256(
                agent.instructions());
        Optional<String> outputSchemaDigest = agent.outputSchema()
                .map(schema -> CanonicalDigests.fields(Map.of(
                        "name", schema.name(),
                        "description", schema.description(),
                        "schema", schema.schema(),
                        "dialect", schema.dialect().uri())));
        return new ManifestAgent(
                agent.id(),
                agent.version(),
                instructionsDigest,
                agent.modelId(),
                outputSchemaDigest,
                tools,
                computeDigest(
                        agent.id(),
                        agent.version(),
                        instructionsDigest,
                        agent.modelId(),
                        outputSchemaDigest,
                        tools));
    }

    public Optional<ManifestTool> findTool(String name) {
        return tools.stream().filter(tool -> tool.name().equals(name)).findFirst();
    }

    static String computeDigest(
            AgentId agentId,
            String version,
            String instructionsDigest,
            String modelId,
            Optional<String> outputSchemaDigest,
            List<ManifestTool> tools) {
        List<String> canonicalTools = new ArrayList<>(tools.stream()
                .map(ManifestTool::canonical)
                .toList());
        canonicalTools.sort(String::compareTo);
        return CanonicalDigests.fields(Map.of(
                "agentId", agentId.value(),
                "version", version,
                "instructionsDigest", instructionsDigest,
                "modelId", modelId,
                "outputSchemaDigest", outputSchemaDigest.orElse(""),
                "tools", canonicalTools));
    }
}
