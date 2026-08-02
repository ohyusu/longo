package com.alibaba.compileflow.agent.governance;

import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Length-prefixed canonical encoding and SHA-256 helpers. */
final class CanonicalDigests {

    private CanonicalDigests() {
    }

    static String sha256(String value) {
        Objects.requireNonNull(value, "value");
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    static String fields(Map<String, ?> fields) {
        Objects.requireNonNull(fields, "fields");
        StringBuilder canonical = new StringBuilder("cf-agent-canonical=1\n");
        fields.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> appendField(
                        canonical, entry.getKey(), encode(entry.getValue())));
        return sha256(canonical.toString());
    }

    static String encode(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String text) {
            return "s:" + text.length() + ":" + text;
        }
        if (value instanceof Number || value instanceof Boolean
                || value instanceof Enum<?>) {
            return "v:" + value;
        }
        if (value instanceof Map<?, ?> map) {
            List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
            entries.sort(Comparator.comparing(entry ->
                    Objects.toString(entry.getKey())));
            StringBuilder result = new StringBuilder("m:");
            for (Map.Entry<?, ?> entry : entries) {
                appendField(
                        result,
                        Objects.toString(entry.getKey()),
                        encode(entry.getValue()));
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
                appendField(
                        result,
                        Integer.toString(index),
                        encode(Array.get(value, index)));
            }
            return result.toString();
        }
        throw new IllegalArgumentException(
                "Unsupported canonical value type: " + value.getClass().getName());
    }

    static void requireSha256(String digest, String name) {
        Objects.requireNonNull(digest, name);
        if (!digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be lowercase SHA-256");
        }
    }

    private static void appendField(
            StringBuilder target, String name, String value) {
        target.append(name.length()).append(':').append(name)
                .append('=').append(value.length()).append(':').append(value)
                .append('\n');
    }
}
