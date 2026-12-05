package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.session.UpdateSessionRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Exact first-party configuration material encoding; no defaults, authority or runtime access. @hidden */
public final class SessionConfigurationCodec {
    /** Maximum canonical configuration material size in UTF-8 bytes. */
    public static final int MAX_BYTES = 16_384;
    private SessionConfigurationCodec() {}

    /**
     * Encodes one exact configuration and its immutable lineage.
     *
     * @param configuration validated retained configuration
     * @return canonical configuration bytes and their digest
     */
    public static CanonicalMaterial encode(SessionConfiguration configuration) {
        return InternalMaterialCodec.encode(value(configuration), MAX_BYTES);
    }
    /**
     * Projects configuration identity, lineage and limits into exact primitive fields.
     *
     * @param configuration validated retained configuration
     * @return immutable configuration fields with exact decimal count strings
     */
    public static Map<String, Object> value(SessionConfiguration configuration) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("schema", SessionConfiguration.SCHEMA);
        value.put("sessionRef", Map.of("scope", configuration.sessionRef().scope(), "sessionId", configuration.sessionRef().sessionId()));
        value.put("revision", Long.toString(configuration.revision()));
        configuration.commandRef().ifPresent(ref -> value.put("commandRef", Map.of("scope", ref.scope(), "commandId", ref.commandId())));
        configuration.previousRef().ifPresent(ref -> value.put("previousRef", ref));
        value.put("effectiveAfterCommandRevision", Long.toString(configuration.effectiveAfterCommandRevision()));
        value.put("runLimits", limits(configuration.runLimits()));
        value.put("ceiling", limits(configuration.ceiling()));
        return Map.copyOf(value);
    }
    /**
     * Projects an update request without supplying omitted patch fields.
     *
     * @param request exact revision, optional replacements and reset fields
     * @return immutable request fields with reset names in sorted order
     */
    public static Map<String, Object> request(UpdateSessionRequest request) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("expectedRevision", Long.toString(request.expectedRevision()));
        request.maxProviderTurns().ifPresent(n -> value.put("maxProviderTurns", Long.toString(n)));
        request.maxToolCalls().ifPresent(n -> value.put("maxToolCalls", Long.toString(n)));
        request.maxOutputCharacters().ifPresent(n -> value.put("maxOutputCharacters", Long.toString(n)));
        request.maxInputMessages().ifPresent(n -> value.put("maxInputMessages", Long.toString(n)));
        if (!request.resetFields().isEmpty()) value.put("resetFields", request.resetFields().stream().map(UpdateSessionRequest.Field::wireName).sorted().toList());
        return Map.copyOf(value);
    }
    /**
     * Projects all mutable and fixed Run limits without applying defaults.
     *
     * @param limits exact validated Run limits
     * @return immutable complete limit fields using their canonical scalar representations
     */
    public static Map<String, Object> limits(RunLimits limits) {
        Map<String, Object> value = new LinkedHashMap<>(fixedLimits(limits));
        value.put("maxProviderTurns", Integer.toString(limits.maxProviderTurns()));
        value.put("maxToolCalls", Integer.toString(limits.maxToolCalls()));
        value.put("maxOutputCharacters", Long.toString(limits.maxOutputCharacters()));
        value.put("maxInputMessages", Integer.toString(limits.maxInputMessages()));
        return Map.copyOf(value);
    }
    static RestrictedJcs.Value node(SessionConfiguration configuration) { return node(value(configuration)); }
    static RestrictedJcs.Value requestNode(UpdateSessionRequest request) { return node(request(request)); }
    private static RestrictedJcs.Value node(Object value) {
        if (value instanceof String text) return RestrictedJcs.string(text);
        if (value instanceof Map<?, ?> map) {
            Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
            map.forEach((key, item) -> fields.put((String) key, node(item)));
            return RestrictedJcs.object(fields);
        }
        if (value instanceof List<?> list) return RestrictedJcs.array(list.stream().map(SessionConfigurationCodec::node).toList());
        throw new IllegalArgumentException("Unsupported configuration node");
    }

    /**
     * Projects the limit fields that Session configuration patches cannot change.
     *
     * @param limits exact validated Run limits
     * @return immutable token, duration, cost, input-character and usage-evidence limits
     */
    public static Map<String, Object> fixedLimits(RunLimits limits) {
        return Map.of("maxInputTokens", Long.toString(limits.maxInputTokens()), "maxOutputTokens", Long.toString(limits.maxOutputTokens()),
                "maxDuration", limits.maxDuration().toString(), "maxCost", limits.maxCost().toPlainString(),
                "maxInputCharacters", Long.toString(limits.maxInputCharacters()), "usageEvidencePolicy", limits.usageEvidencePolicy().name());
    }
}
