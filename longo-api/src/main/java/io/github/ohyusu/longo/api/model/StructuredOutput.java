package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Final JSON value that has passed the agent's declared output schema.
 *
 * @param schemaName name of the output schema that accepted the value
 * @param json lossless validated JSON value
 */
public record StructuredOutput(String schemaName, String json) {
    /**
     * Retains the supplied schema-validated JSON value after checking its carrier bounds.
     *
     * @param schemaName name of the output schema that accepted the value
     * @param json lossless validated JSON value
     */
    public StructuredOutput {
        schemaName = ApiValues.requireText(schemaName, "schemaName", 128);
        json = ApiValues.requireNonBlankContent(json, "json", 4_194_304);
    }

    @Override
    public String toString() {
        return "StructuredOutput[schemaName=" + schemaName + ", jsonChars=" + json.length() + ']';
    }
}
