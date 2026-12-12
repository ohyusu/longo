package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Exact Provider-proposed input value for one Tool call.
 *
 * <p>The input never declares its own schema or grammar. Validation authority
 * belongs to the frozen {@link ToolInputContract} advertised with the exact
 * Tool binding.</p>
 */
public sealed interface ToolInput permits ToolInput.Json, ToolInput.FreeForm {
    /**
     * {@return exact unparsed Provider input}
     */
    String raw();

    /**
     * Creates a losslessly retained JSON input.
     *
     * @param rawJson exact Provider JSON string
     * @return JSON input value
     */
    static Json json(String rawJson) {
        return new Json(rawJson);
    }

    /**
     * Creates a losslessly retained free-form input.
     *
     * @param rawText exact Provider text
     * @return free-form input value
     */
    static FreeForm freeForm(String rawText) {
        return new FreeForm(rawText);
    }

    /**
     * Lossless JSON Tool input.
     *
     * @param raw exact JSON before validation or canonicalization
     */
    record Json(String raw) implements ToolInput {
        /**
         * Preserves exact Provider bytes represented by the UTF-16 string.
         *
         * @param raw exact JSON before validation or canonicalization
         */
        public Json {
            raw = ApiValues.requireContent(raw, "raw", 1_048_576);
        }

        @Override
        public final String toString() {
            return "Json[characters=" + raw.length() + "]";
        }
    }

    /**
     * Lossless non-JSON Tool input.
     *
     * @param raw exact free-form text
     */
    record FreeForm(String raw) implements ToolInput {
        /**
         * Preserves exact Provider input, including an empty value.
         *
         * @param raw exact free-form text
         */
        public FreeForm {
            raw = ApiValues.requireContent(raw, "raw", 1_048_576);
        }

        @Override
        public final String toString() {
            return "FreeForm[characters=" + raw.length() + "]";
        }
    }
}
