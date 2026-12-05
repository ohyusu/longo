package io.github.ohyusu.longo.governance.manifest;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Tool contract admitted by an application release.
 */
public record ManifestTool(String name, String schemaDigest, String effectDigest, String contractDigest) {
    /**
     * @param name exact tool identity
     * @param schemaDigest digest of schema and dialect declarations
     * @param effectDigest digest of exact effect kind and timeout declarations
     * @param contractDigest digest of the complete executable tool contract
     */
    public ManifestTool {
        name = ApiValues.requireText(name, "name", 128);
        CanonicalDigests.requireSha256(schemaDigest, "schemaDigest");
        CanonicalDigests.requireSha256(effectDigest, "effectDigest");
        CanonicalDigests.requireSha256(contractDigest, "contractDigest");
    }

    /**
     * @param tool exact executable Tool binding
     * @return portable digested manifest contract
     */
    public static ManifestTool from(Tool tool) {
        return new ManifestTool(tool.spec().name(), AgentDefinitionDigests.toolSchema(tool.spec()),
                AgentDefinitionDigests.toolEffect(tool), AgentDefinitionDigests.tool(tool));
    }
}
