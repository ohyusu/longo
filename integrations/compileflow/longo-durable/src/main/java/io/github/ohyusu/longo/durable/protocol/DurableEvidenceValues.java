package io.github.ohyusu.longo.durable.protocol;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Payload budgets are distinct from the small model-option and Process-state budgets.
 */
final class DurableEvidenceValues {
    private DurableEvidenceValues() {
    }

    static Map<String, Object> freeze(Map<String, Object> value) {
        return copyMap(value, 0, new Budget());
    }

    private static Map<String, Object> copyMap(Map<?, ?> values, int depth, Budget budget) {
        budget.enter(depth);
        if (values.size() > 1024) {
            throw new IllegalArgumentException("Evidence object exceeds 1024 fields");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (!(key instanceof String text) || text.length() > 256) {
                throw new IllegalArgumentException("Evidence keys must be bounded strings");
            }
            budget.text(text);
            result.put(text, copy(value, depth + 1, budget));
        });
        return Collections.unmodifiableMap(result);
    }

    private static Object copy(Object value, int depth, Budget budget) {
        budget.enter(depth);
        Objects.requireNonNull(value, "evidence value");
        if (value instanceof String text) {
            budget.text(text);
            return text;
        }
        if (value instanceof Boolean || value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof BigInteger || value instanceof BigDecimal) {
            return value;
        }
        if (value instanceof Double number && Double.isFinite(number)) {
            return value;
        }
        if (value instanceof Float number && Float.isFinite(number)) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            return copyMap(map, depth, budget);
        }
        if (value instanceof List<?> list) {
            if (list.size() > 100_000) {
                throw new IllegalArgumentException("Evidence list exceeds 100000 items");
            }
            List<Object> result = new ArrayList<>(list.size());
            list.forEach(item -> result.add(copy(item, depth + 1, budget)));
            return Collections.unmodifiableList(result);
        }
        throw new IllegalArgumentException("Evidence must contain only finite JSON values");
    }

    private static final class Budget {
        private int nodes;
        private long characters;

        void enter(int depth) {
            if (depth > 32 || ++nodes > 1_000_000) {
                throw new IllegalArgumentException("Evidence structure exceeds its budget");
            }
        }

        void text(String text) {
            characters += text.length();
            if (characters > 64 * 1024 * 1024) {
                throw new IllegalArgumentException("Evidence text exceeds its budget");
            }
        }
    }
}
