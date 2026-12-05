package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.CredentialRef;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.net.URI;
import java.util.*;

/** Exact published Coding behavior. Credentials and resource paths are resolved by the trusted Host. @hidden */
public record ManagedWorkspaceReleaseSpec(String definitionVersion, String instructions, ScopeContext source,
        String executionDomainRef, Model model, long approvalWindowMillis, long toolTimeoutMillis,
        boolean commandsEnabled, boolean shellEnabled) {
    public static final String SCHEMA = "cfa.workspace-release-spec/2";
    public static final int MAX_BYTES = 131_072;
    /** Runtime modelId is opaque; providerModelId is the exact Provider request selector. Neither is inferred from the other. */
    public record Model(String providerId, String modelId, String providerModelId, String endpointUri, String endpointAuthorityId,
            String accountId, CredentialRef credential, Map<String, String> options, long responseWindowMillis) {
        public Model {
            providerId = WireScalars.opaqueRef(providerId, "providerId"); modelId = text(modelId, 256);
            providerModelId = text(providerModelId, 256);
            if (!providerModelId.equals(providerModelId.trim())) throw invalid();
            URI endpoint = URI.create(text(endpointUri, 4096));
            if (!("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme()))
                    || endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null
                    || endpoint.getQuery() != null || !endpoint.normalize().equals(endpoint)) throw invalid();
            endpointAuthorityId = WireScalars.opaqueRef(endpointAuthorityId, "endpointAuthorityId");
            accountId = WireScalars.opaqueRef(accountId, "accountId"); Objects.requireNonNull(credential);
            options = Map.copyOf(options);
            if (!Set.of("maxOutputTokens", "reasoningEffort").containsAll(options.keySet())) throw invalid();
            options.forEach((key, value) -> text(value, 128));
            if (options.containsKey("maxOutputTokens")) {
                long count = WireScalars.parsePositiveCount(options.get("maxOutputTokens"), "maxOutputTokens");
                if (count > 1_000_000) throw invalid();
            }
            duration(responseWindowMillis, 600_000);
        }
        @Override public String toString() { return "WorkspaceModelSpec[redacted]"; }
    }
    public ManagedWorkspaceReleaseSpec {
        definitionVersion = WireScalars.opaqueRef(definitionVersion, "definitionVersion");
        instructions = text(instructions, 32_768); Objects.requireNonNull(source); Objects.requireNonNull(model);
        executionDomainRef = WireScalars.digest(executionDomainRef, "executionDomainRef");
        duration(approvalWindowMillis, 86_400_000); duration(toolTimeoutMillis, 86_400_000);
        if (shellEnabled && !commandsEnabled) throw invalid();
    }
    public byte[] bytes() {
        return InternalMaterialCodec.encode(Map.of("schema", SCHEMA, "definitionVersion", definitionVersion,
                "instructions", instructions, "source", Map.of("authorityId", source.authorityId(), "tenantId", source.tenantId(),
                        "applicationId", source.applicationId()), "executionDomainRef", executionDomainRef,
                "model", Map.of("providerId", model.providerId(), "modelId", model.modelId(), "providerModelId", model.providerModelId(), "endpointUri", model.endpointUri(),
                        "endpointAuthorityId", model.endpointAuthorityId(), "accountId", model.accountId(),
                        "credential", Map.of("authorityId", model.credential().authorityId(), "logicalId", model.credential().logicalId()),
                        "options", model.options(), "responseWindowMillis", Long.toString(model.responseWindowMillis())),
                "approvalWindowMillis", Long.toString(approvalWindowMillis), "toolTimeoutMillis", Long.toString(toolTimeoutMillis),
                "commandsEnabled", commandsEnabled, "shellEnabled", shellEnabled), MAX_BYTES).bytes();
    }
    public static ManagedWorkspaceReleaseSpec read(byte[] bytes) {
        var f = object(StrictJsonReader.read(bytes, MAX_BYTES).root(), Set.of("schema", "definitionVersion", "instructions",
                "source", "executionDomainRef", "model", "approvalWindowMillis", "toolTimeoutMillis", "commandsEnabled", "shellEnabled"));
        if (!SCHEMA.equals(string(f, "schema")))
            throw new IllegalArgumentException("Unsupported Workspace Release specification schema; explicit providerModelId requires /2");
        var s = object(f.get("source"), Set.of("authorityId", "tenantId", "applicationId"));
        var m = object(f.get("model"), Set.of("providerId", "modelId", "providerModelId", "endpointUri", "endpointAuthorityId", "accountId", "credential", "options", "responseWindowMillis"));
        var c = object(m.get("credential"), Set.of("authorityId", "logicalId"));
        if (!(m.get("options") instanceof RawJsonValue.ObjectValue opts)) throw invalid();
        Map<String, String> options = new TreeMap<>(); opts.members().forEach((key, value) -> options.put(key, string(opts.members(), key)));
        var result = new ManagedWorkspaceReleaseSpec(string(f, "definitionVersion"), string(f, "instructions"),
                new ScopeContext(string(s, "authorityId"), string(s, "tenantId"), string(s, "applicationId")),
                string(f, "executionDomainRef"), new Model(string(m, "providerId"), string(m, "modelId"), string(m, "providerModelId"), string(m, "endpointUri"),
                string(m, "endpointAuthorityId"), string(m, "accountId"), new CredentialRef(string(c, "authorityId"), string(c, "logicalId")),
                options, count(m, "responseWindowMillis")), count(f, "approvalWindowMillis"), count(f, "toolTimeoutMillis"),
                bool(f, "commandsEnabled"), bool(f, "shellEnabled"));
        if (!Arrays.equals(bytes, result.bytes())) throw invalid(); return result;
    }
    private static Map<String, RawJsonValue> object(RawJsonValue value, Set<String> fields) {
        if (!(value instanceof RawJsonValue.ObjectValue object) || !object.members().keySet().equals(fields)) throw invalid();
        return object.members();
    }
    private static String string(Map<String, RawJsonValue> values, String field) {
        if (!(values.get(field) instanceof RawJsonValue.StringValue value)) throw invalid(); return value.value();
    }
    private static boolean bool(Map<String, RawJsonValue> values, String field) {
        if (!(values.get(field) instanceof RawJsonValue.BooleanValue value)) throw invalid(); return value.value();
    }
    private static long count(Map<String, RawJsonValue> values, String field) { return WireScalars.parsePositiveCount(string(values, field), field); }
    private static String text(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max || value.indexOf('\0') >= 0) throw invalid(); return value;
    }
    private static void duration(long value, long max) { if (value < 1 || value > max) throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid Workspace Release specification"); }
    @Override public String toString() { return "WorkspaceReleaseSpec[redacted]"; }
}
