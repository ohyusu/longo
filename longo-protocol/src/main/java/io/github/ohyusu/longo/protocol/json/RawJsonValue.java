package io.github.ohyusu.longo.protocol.json;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable syntax values retained before a request version is selected.
 *
 * <p>This is an unstable first-party implementation, not a supported extension
 * contract. Presence, JSON null and number spelling are distinct. These values
 * establish neither current request semantics nor authority.</p>
 */
public sealed interface RawJsonValue
        permits RawJsonValue.ObjectValue, RawJsonValue.ArrayValue, RawJsonValue.StringValue,
        RawJsonValue.NumberValue, RawJsonValue.BooleanValue, RawJsonValue.NullValue {
    /**
     * An object with exact decoded names in encounter order.
     * This is an unstable first-party syntax value.
     */
    final class ObjectValue implements RawJsonValue {
        private final Map<String, RawJsonValue> members;

        ObjectValue(Map<String, RawJsonValue> members) {
            Objects.requireNonNull(members, "members");
            Map<String, RawJsonValue> copy = new LinkedHashMap<>();
            members.forEach((name, value) -> copy.put(Objects.requireNonNull(name, "name"),
                    Objects.requireNonNull(value, "value")));
            this.members = Collections.unmodifiableMap(copy);
        }

        /**
         * Returns the immutable members in their original encounter order.
         *
         * @return exact decoded member names and immutable values
         */
        public Map<String, RawJsonValue> members() {
            return members;
        }

        /**
         * Looks up one exact decoded name without normalizing it.
         *
         * @param exactName exact decoded member name
         * @return absence, or a value which can itself be JSON null
         */
        public Optional<RawJsonValue> member(String exactName) {
            return Optional.ofNullable(members.get(Objects.requireNonNull(exactName, "exactName")));
        }

        @Override
        public String toString() {
            return "ObjectValue[redacted]";
        }
    }

    /**
     * An ordered immutable array.
     * This is an unstable first-party syntax value.
     */
    final class ArrayValue implements RawJsonValue {
        private final List<RawJsonValue> elements;

        ArrayValue(List<RawJsonValue> elements) {
            this.elements = List.copyOf(elements);
        }

        /**
         * Returns the immutable elements without reordering them.
         *
         * @return ordered immutable values
         */
        public List<RawJsonValue> elements() {
            return elements;
        }

        @Override
        public String toString() {
            return "ArrayValue[redacted]";
        }
    }

    /**
     * Exact decoded text, without normalization.
     * This is an unstable first-party syntax value.
     */
    final class StringValue implements RawJsonValue {
        private final String value;

        StringValue(String value) {
            this.value = Objects.requireNonNull(value, "value");
        }

        /**
         * Returns the decoded text exactly as parsed.
         *
         * @return exact decoded text
         */
        public String value() {
            return value;
        }

        @Override
        public String toString() {
            return "StringValue[redacted]";
        }
    }

    /**
     * A JSON number token retained without conversion to a numeric type.
     * This is an unstable first-party syntax value.
     */
    final class NumberValue implements RawJsonValue {
        private final String lexeme;

        NumberValue(String lexeme) {
            this.lexeme = Objects.requireNonNull(lexeme, "lexeme");
        }

        /**
         * Returns the exact number spelling, including sign and exponent.
         *
         * @return original number token text
         */
        public String lexeme() {
            return lexeme;
        }

        @Override
        public String toString() {
            return "NumberValue[redacted]";
        }
    }

    /**
     * A JSON boolean.
     * This is an unstable first-party syntax value.
     */
    final class BooleanValue implements RawJsonValue {
        private final boolean value;

        BooleanValue(boolean value) {
            this.value = value;
        }

        /**
         * Returns the parsed boolean.
         *
         * @return parsed boolean value
         */
        public boolean value() {
            return value;
        }

        @Override
        public String toString() {
            return "BooleanValue[redacted]";
        }
    }

    /**
     * Explicit JSON null, distinct from an absent object member.
     * This is an unstable first-party syntax value.
     */
    enum NullValue implements RawJsonValue {
        /**
         * The immutable JSON null value.
         */
        INSTANCE;
        @Override
        public String toString() {
            return "NullValue[redacted]";
        }
    }
}
