package com.alibaba.compileflow.agent.api.internal;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Internal validation and immutable-copy helpers used by API value types.
 * This class is public only so sibling artifacts can share invariants; it is
 * not an application extension point and has no compatibility guarantee.
 */
public final class AgentApiValues {

    private AgentApiValues() {
    }

    /**
     * Trims and validates non-blank text.
     *
     * @param value input text
     * @param name value name used in failures
     * @param maxLength maximum normalized length
     * @return normalized text
     */
    public static String requireText(
            String value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        if (normalized.length() > maxLength) {
            throw new IllegalArgumentException(
                    name + " must be at most " + maxLength + " characters");
        }
        return normalized;
    }

    /**
     * Validates content without changing whitespace.
     *
     * @param value input content
     * @param name value name used in failures
     * @param maxLength maximum content length
     * @return the original content
     */
    public static String requireContent(
            String value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(
                    name + " must be at most " + maxLength + " characters");
        }
        return value;
    }

    /**
     * Makes a null-rejecting immutable list copy.
     *
     * @param values source values
     * @param name value name used in failures
     * @param <T> element type
     * @return immutable copy
     */
    public static <T> List<T> immutableList(
            List<T> values, String name) {
        Objects.requireNonNull(values, name);
        return List.copyOf(values);
    }

    /**
     * Makes a null-rejecting immutable set copy.
     *
     * @param values source values
     * @param name value name used in failures
     * @param <T> element type
     * @return immutable copy
     */
    public static <T> Set<T> immutableSet(
            Set<T> values, String name) {
        Objects.requireNonNull(values, name);
        return Set.copyOf(values);
    }

    /**
     * Makes a null-rejecting immutable map copy.
     *
     * @param values source values
     * @param name value name used in failures
     * @param <K> key type
     * @param <V> value type
     * @return immutable copy
     */
    public static <K, V> Map<K, V> immutableMap(
            Map<K, V> values, String name) {
        Objects.requireNonNull(values, name);
        return Map.copyOf(values);
    }

    /**
     * Deep immutable copy for provider-neutral model options. Values are
     * deliberately restricted to JSON-like scalar, list and string-keyed map
     * shapes so an immutable Agent definition cannot be mutated through an
     * opaque option object after construction.
     *
     * @param values source option map
     * @param name value name used in failures
     * @return deeply immutable copy
     */
    public static Map<String, Object> immutableOptions(
            Map<String, ?> values, String name) {
        Objects.requireNonNull(values, name);
        OptionBudget budget = new OptionBudget();
        return copyOptionMap(values, name, 0, budget);
    }

    /**
     * Validates and freezes a bounded string map using standard limits.
     *
     * @param values source map
     * @param name value name used in failures
     * @return immutable normalized copy
     */
    public static Map<String, String> immutableStringMap(
            Map<String, String> values, String name) {
        return immutableStringMap(
                values, name, 128, 256, 8_192, 65_536);
    }

    /**
     * Validates and freezes a string map with explicit limits.
     *
     * @param values source map
     * @param name value name used in failures
     * @param maxEntries maximum entries
     * @param maxKeyLength maximum normalized key length
     * @param maxValueLength maximum value length
     * @param maxCharacters maximum aggregate key/value characters
     * @return immutable normalized copy
     */
    public static Map<String, String> immutableStringMap(
            Map<String, String> values,
            String name,
            int maxEntries,
            int maxKeyLength,
            int maxValueLength,
            int maxCharacters) {
        Objects.requireNonNull(values, name);
        if (values.size() > maxEntries) {
            throw new IllegalArgumentException(
                    name + " must contain at most " + maxEntries + " entries");
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>();
        long characters = 0;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = requireText(
                    entry.getKey(), name + " key", maxKeyLength);
            String value = requireContent(
                    entry.getValue(), name + " value", maxValueLength);
            characters += (long) key.length() + value.length();
            if (characters > maxCharacters) {
                throw new IllegalArgumentException(
                        name + " must contain at most " + maxCharacters
                                + " characters");
            }
            if (copy.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException(
                        name + " contains duplicate normalized key: " + key);
            }
        }
        return Map.copyOf(copy);
    }

    /**
     * Requires a non-null instant.
     *
     * @param value instant
     * @param name value name used in failures
     * @return the supplied instant
     */
    public static Instant requireInstant(Instant value, String name) {
        return Objects.requireNonNull(value, name);
    }

    private static Map<String, Object> copyOptionMap(
            Map<?, ?> values,
            String name,
            int depth,
            OptionBudget budget) {
        if (depth > 8) {
            throw new IllegalArgumentException(
                    name + " must be at most 8 levels deep");
        }
        if (values.size() > 128) {
            throw new IllegalArgumentException(
                    name + " must contain at most 128 entries per object");
        }
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String rawKey)) {
                throw new IllegalArgumentException(
                        name + " keys must be strings");
            }
            String key = requireText(rawKey, name + " key", 256);
            budget.addNode(name);
            budget.addCharacters(key.length(), name);
            Object value = copyOptionValue(
                    entry.getValue(), name + "." + key, depth + 1, budget);
            if (copy.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException(
                        name + " contains duplicate normalized key: " + key);
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object copyOptionValue(
            Object value,
            String name,
            int depth,
            OptionBudget budget) {
        Objects.requireNonNull(value, name);
        budget.addNode(name);
        if (value instanceof String text) {
            requireContent(text, name, 65_536);
            budget.addCharacters(text.length(), name);
            return text;
        }
        if (value instanceof Boolean
                || value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long
                || value instanceof BigInteger
                || value instanceof BigDecimal) {
            return value;
        }
        if (value instanceof Float floating) {
            if (!Float.isFinite(floating)) {
                throw new IllegalArgumentException(name + " must be finite");
            }
            return floating;
        }
        if (value instanceof Double floating) {
            if (!Double.isFinite(floating)) {
                throw new IllegalArgumentException(name + " must be finite");
            }
            return floating;
        }
        if (value instanceof List<?> list) {
            if (depth > 8) {
                throw new IllegalArgumentException(
                        name + " must be at most 8 levels deep");
            }
            if (list.size() > 4_096) {
                throw new IllegalArgumentException(
                        name + " must contain at most 4,096 list values");
            }
            java.util.ArrayList<Object> copy =
                    new java.util.ArrayList<>(list.size());
            for (int index = 0; index < list.size(); index++) {
                copy.add(copyOptionValue(
                        list.get(index),
                        name + "[" + index + "]",
                        depth + 1,
                        budget));
            }
            return List.copyOf(copy);
        }
        if (value instanceof Map<?, ?> map) {
            return copyOptionMap(map, name, depth, budget);
        }
        throw new IllegalArgumentException(
                name + " has unsupported option type: "
                        + value.getClass().getName());
    }

    private static final class OptionBudget {
        private int nodes;
        private long characters;

        private void addNode(String name) {
            nodes++;
            if (nodes > 8_192) {
                throw new IllegalArgumentException(
                        name + " exceeds the 8,192 option-node limit");
            }
        }

        private void addCharacters(long count, String name) {
            characters += count;
            if (characters > 1_048_576) {
                throw new IllegalArgumentException(
                        name + " exceeds the 1 MiB option text limit");
            }
        }
    }
}
