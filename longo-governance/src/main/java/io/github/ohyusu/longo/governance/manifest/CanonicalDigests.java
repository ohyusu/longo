package io.github.ohyusu.longo.governance.manifest;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Length-prefixed canonical encoding and SHA-256 helpers.
 */
public final class CanonicalDigests {
    private CanonicalDigests() {
    }

    /**
     * @param value exact Java text to hash without replacing unpaired code units
     * @return lower-case SHA-256 digest
     */
    public static String sha256(String value) {
        return ExactTextDigests.sha256(value);
    }

    /**
     * Canonically orders, encodes and hashes a named field set.
     *
     * @param fields named semantic values
     * @return lower-case SHA-256 digest
     */
    public static String fields(Map<String, ?> fields) {
        Objects.requireNonNull(fields, "fields");
        StringBuilder canonical = new StringBuilder("cf-agent-canonical=1\n");
        fields
            .entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> appendField(canonical, entry.getKey(), encode(entry.getValue())));
        return sha256(canonical.toString());
    }

    /**
     * Encodes a supported scalar, map, iterable or array with explicit boundaries.
     *
     * @param value semantic value to encode
     * @return canonical textual projection
     */
    public static String encode(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String text) {
            return "s:" + text.length() + ":" + text;
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof Enum<?>) {
            return "v:" + value;
        }
        if (value instanceof Map<?, ?> map) {
            List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
            entries.sort(Comparator.comparing(entry -> Objects.toString(entry.getKey())));
            StringBuilder result = new StringBuilder("m:");
            for (Map.Entry<?, ?> entry : entries) {
                appendField(result, Objects.toString(entry.getKey()), encode(entry.getValue()));
            }
            return result.toString();
        }
        if (value instanceof Iterable<?> iterable) {
            StringBuilder result = new StringBuilder("l:");
            int index = 0;
            for (Object element : iterable) {
                appendField(result, Integer.toString(index++), encode(element));
            }
            return result.toString();
        }
        if (value.getClass().isArray()) {
            StringBuilder result = new StringBuilder("a:");
            for (int index = 0; index < Array.getLength(value); index++) {
                appendField(result, Integer.toString(index), encode(Array.get(value, index)));
            }
            return result.toString();
        }
        throw new IllegalArgumentException("Unsupported canonical value type: " + value.getClass().getName());
    }

    /**
     * Validates a lower-case SHA-256 value.
     *
     * @param digest candidate digest
     * @param name argument name used in validation failures
     */
    public static void requireSha256(String digest, String name) {
        Objects.requireNonNull(digest, name);
        if (!digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be lowercase SHA-256");
        }
    }

    private static void appendField(StringBuilder target, String name, String value) {
        target
            .append(name.length())
            .append(':')
            .append(name)
            .append('=')
            .append(value.length())
            .append(':')
            .append(value)
            .append('\n');
    }
}
