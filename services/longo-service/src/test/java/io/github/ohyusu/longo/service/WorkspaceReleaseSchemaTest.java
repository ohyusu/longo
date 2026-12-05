package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Publication schema gate only; no trusted deployment, retained artifact or execution qualification. */
class WorkspaceReleaseSchemaTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void oneCurrentGrammarAcceptsBaseReviewedAndWorkspaceDeclarations() throws Exception {
        for (String kind : List.of("WORKSPACE_MUTATION", "WORKSPACE_COMMAND")) {
            var manifest = fixture();
            tool(manifest).put("kind", kind);
            assertEquals("compileflow-agent.release/v1", manifest.get("schema"));
            assertTrue(valid(manifest));
            reviewed(manifest);
            assertTrue(valid(manifest));
            for (String unsupported : List.of("compileflow-agent.release/v2", "compileflow-agent.release/v3")) {
                manifest.put("schema", unsupported);
                assertFalse(valid(manifest));
            }
        }
        var base = fixture();
        base.put("toolBindings", Map.of());
        base.put("resourceContracts", Map.of());
        assertTrue(valid(base));
        reviewed(base);
        assertTrue(valid(base));
        base.put("schema", "compileflow-agent.release/v2");
        assertFalse(valid(base));
    }

    @Test
    void workspaceReviewedSkillsRemainExplicitAndRequireTheirBinding() throws Exception {
        var manifest = fixture();
        reviewed(manifest);
        assertTrue(valid(manifest));
        map(manifest, "policies").remove("skills");
        assertFalse(valid(manifest));
    }

    @Test
    void workspaceCannotDeclareTargetReceiptsCredentialsUnknownKindsOrExtraFields() throws Exception {
        for (var invalid : List.of(Map.entry("kind", "WORKSPACE_UNSAFE"),
                Map.entry("recoveryKind", "QUERY_ORIGINAL_PERMANENT_RECEIPT"),
                Map.entry("effectKind", "READ_ONLY"), Map.entry("credentialSlot", "credential"))) {
            var manifest = fixture();
            tool(manifest).put(invalid.getKey(), invalid.getValue());
            assertFalse(valid(manifest), invalid.getKey());
        }
        var manifest = fixture();
        map(map(manifest, "resourceContracts"), "workspace").put("credentialSlot", "credential");
        assertFalse(valid(manifest));
        manifest = fixture();
        map(map(manifest, "resourceContracts"), "workspace").put("executionDomainRef", "unqualified-domain");
        assertFalse(valid(manifest));
        manifest = fixture();
        manifest.put("schema", "compileflow-agent.release/v4");
        assertFalse(valid(manifest));
    }

    @Test
    void requiredWorkspaceFieldsCannotBeDropped() throws Exception {
        for (String key : List.of("observeImplementation", "prepareImplementation", "resourceSlot", "recoveryKind")) {
            var manifest = fixture();
            tool(manifest).remove(key);
            assertFalse(valid(manifest), key);
        }
        var manifest = fixture();
        map(map(manifest, "resourceContracts"), "workspace").remove("executionDomainRef");
        assertFalse(valid(manifest));
    }

    private static void reviewed(Map<String, Object> manifest) {
        var policies = map(manifest, "policies");
        var policy = map(policies, "step");
        var content = map(policy, "configuration");
        policies.put("skills", policy);
        policies.put("skillMaterials", Map.of("chunks", List.of(content.get("content")), "reviewPolicy", content,
                "review", content, "evidence", List.of()));
    }

    private static boolean valid(Map<String, Object> manifest) throws Exception {
        var schema = JsonOutputSchema.of("release_manifest", new String(resource("release-manifest.schema.json"),
                StandardCharsets.UTF_8));
        return new OfflineJsonSchemaValidator().validateOutput(schema, JSON.writeValueAsString(manifest)).valid();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fixture() throws Exception {
        return JSON.readValue(resource("workspace-release-v3.json"), Map.class);
    }

    private static Map<String, Object> tool(Map<String, Object> manifest) {
        return map(map(manifest, "toolBindings"), "workspace");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> value, String key) {
        return (Map<String, Object>) value.get(key);
    }

    private static byte[] resource(String name) throws Exception {
        try (var input = WorkspaceReleaseSchemaTest.class.getResourceAsStream(name)) {
            return Objects.requireNonNull(input, name).readAllBytes();
        }
    }
}
