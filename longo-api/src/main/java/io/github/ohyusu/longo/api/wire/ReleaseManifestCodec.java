package io.github.ohyusu.longo.api.wire;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Canonical encoding for the closed primitive domain of a Release manifest.
 * The trusted publisher separately validates its complete schema and closure.
 * This writer uses the same JCS implementation as command and profile materials.
 * @hidden
 */
public final class ReleaseManifestCodec {
    /**
     * Complete canonical manifest bound.
     */
    public static final int MAX_BYTES = 262_144;

    private ReleaseManifestCodec() {
    }

    /**
     * Encodes one Release declaration with exact array order. Values may only be
     * strings, booleans, string-keyed maps or lists; numbers and null are forbidden.
     * No classpath, URL, artifact, credential or extension code is accessed.
     * @param manifest trusted parsed primitive declaration, copied before encoding
     * @return canonical bytes and digest, without publication or execution authority
     */
    public static CanonicalMaterial encode(Map<String, ?> manifest) {
        Objects.requireNonNull(manifest, "manifest");
        if (!"compileflow-agent.release/v1".equals(manifest.get("schema"))) {
            throw new IllegalArgumentException("Unsupported Release schema");
        }
        return new CanonicalMaterial(RestrictedJcs.encode(node(manifest, 0, new Budget()), MAX_BYTES));
    }

    private static RestrictedJcs.Value node(Object value, int depth, Budget budget) {
        if (depth > 48 || ++budget.nodes > 32_768) {
            throw new IllegalArgumentException("Release declaration exceeds structural bounds");
        }
        if (value instanceof String text) {
            budget.text(text);
            return RestrictedJcs.string(text);
        }
        if (value instanceof Boolean bool) {
            return RestrictedJcs.bool(bool);
        }
        if (value instanceof List<?> list) {
            List<RestrictedJcs.Value> values = new ArrayList<>();
            for (Object member : list) {
                values.add(node(member, depth + 1, budget));
            }
            return RestrictedJcs.array(values);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("Release field names must be strings");
                }
                budget.text(key);
                if (fields.putIfAbsent(key, node(entry.getValue(), depth + 1, budget)) != null) {
                    throw new IllegalArgumentException("Duplicate Release field");
                }
            }
            return RestrictedJcs.object(fields);
        }
        throw new IllegalArgumentException("Unsupported Release primitive value");
    }

    private static final class Budget {
        private int nodes;
        private int characters;

        private void text(String value) {
            if (value.length() > MAX_BYTES - characters) {
                throw new IllegalArgumentException("Release declaration exceeds its text bound");
            }
            characters += value.length();
        }
    }
}
