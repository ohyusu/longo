package io.github.ohyusu.longo.api.wire;

import java.util.*;

/**
 * First-party restricted primitive bridge to the existing JCS writer. It does not verify a material schema,
 * referenced bytes, current authorization or fact provenance. Callers must supply validated typed fields. @hidden
 */
public final class InternalMaterialCodec {
    private InternalMaterialCodec() {
    }

    /**
     * Encodes validated typed fields as bounded canonical material.
     * Only text, booleans, lists and objects with string keys are accepted; this method grants no authority.
     *
     * @param trustedTypedFields caller-validated fields to encode recursively
     * @param maxBytes maximum encoded bytes, from 1 through 16 MiB
     * @return canonical UTF-8 bytes and their digest
     */
    public static CanonicalMaterial encode(Map<String, ?> trustedTypedFields, int maxBytes) {
        Objects.requireNonNull(trustedTypedFields, "trustedTypedFields");
        if (maxBytes < 1 || maxBytes > 16 * 1024 * 1024) {
            throw new IllegalArgumentException("Material size bound");
        }
        return new CanonicalMaterial(RestrictedJcs.encode(node(trustedTypedFields, 1, new int[1]), maxBytes));
    }

    static RestrictedJcs.Value node(Object value, int depth, int[] nodes) {
        if (depth > 64 || ++nodes[0] > 262144) {
            throw new IllegalArgumentException("Material structural bound");
        }
        if (value instanceof String text) {
            return RestrictedJcs.string(text);
        }
        if (value instanceof Boolean bool) {
            return RestrictedJcs.bool(bool);
        }
        if (value instanceof List<?> values) {
            List<RestrictedJcs.Value> result = new ArrayList<>(values.size());
            for (Object member : values) {
                result.add(node(member, depth + 1, nodes));
            }
            return RestrictedJcs.array(result);
        }
        if (value instanceof Map<?, ?> values) {
            Map<String, RestrictedJcs.Value> result = new LinkedHashMap<>();
            for (var entry : values.entrySet()) {
                if (!(entry.getKey() instanceof String name)) {
                    throw new IllegalArgumentException("Material field name");
                }
                if (result.putIfAbsent(name, node(entry.getValue(), depth + 1, nodes)) != null) {
                    throw new IllegalArgumentException("Duplicate material field");
                }
            }
            return RestrictedJcs.object(result);
        }
        throw new IllegalArgumentException("Material primitive must be text, boolean, list or object");
    }
}
