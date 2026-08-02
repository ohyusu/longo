package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Tool contract admitted by an application release. */
public record ManifestTool(
        String name,
        String schemaDigest,
        String effectDigest,
        String contractDigest,
        Set<String> requiredCapabilities) {

    public ManifestTool {
        name = AgentApiValues.requireText(name, "name", 128);
        CanonicalDigests.requireSha256(schemaDigest, "schemaDigest");
        CanonicalDigests.requireSha256(effectDigest, "effectDigest");
        CanonicalDigests.requireSha256(contractDigest, "contractDigest");
        requiredCapabilities = Set.copyOf(requiredCapabilities);
    }

    public static ManifestTool from(ToolSpec tool) {
        return new ManifestTool(
                tool.name(),
                ToolContractDigests.schema(tool),
                ToolContractDigests.effect(tool.effect()),
                ToolContractDigests.contract(tool),
                tool.requiredCapabilities());
    }

    String canonical() {
        List<String> capabilities = new ArrayList<>(requiredCapabilities);
        capabilities.sort(String::compareTo);
        return CanonicalDigests.encode(MapBuilder.of(
                "name", name,
                "schema", schemaDigest,
                "effect", effectDigest,
                "contract", contractDigest,
                "capabilities", capabilities));
    }

    private static final class MapBuilder {
        private MapBuilder() {
        }

        private static java.util.Map<String, Object> of(
                String k1, Object v1,
                String k2, Object v2,
                String k3, Object v3,
                String k4, Object v4,
                String k5, Object v5) {
            java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
            values.put(k1, v1);
            values.put(k2, v2);
            values.put(k3, v3);
            values.put(k4, v4);
            values.put(k5, v5);
            return values;
        }
    }
}
