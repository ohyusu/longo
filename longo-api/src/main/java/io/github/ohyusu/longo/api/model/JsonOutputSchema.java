package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import java.util.Objects;

/**
 * Provider-neutral contract for a final JSON response. The kernel validates the
 * schema and the committed response locally; Java object mapping belongs to an
 * adapter or the host application.
 *
 * @param name stable schema name exposed to the provider
 * @param description optional provider-visible guidance
 * @param schema lossless JSON Schema document
 * @param dialect dialect governing the schema
 */
public record JsonOutputSchema(String name, String description, String schema, JsonSchemaDialect dialect) {
    /**
     * Validates and retains the provider-neutral output contract.
     *
     * @param name stable schema name exposed to the provider
     * @param description optional provider-visible guidance
     * @param schema lossless JSON Schema document
     * @param dialect dialect governing the schema
     */
    public JsonOutputSchema {
        name = ApiValues.requireText(name, "name", 128);
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]{0,127}")) {
            throw new IllegalArgumentException(
                    "name must start with a letter and contain only letters, " + "digits, '_' or '-'");
        }
        description = ApiValues.requireContent(description, "description", 4_096);
        schema = ApiValues.requireNonBlankContent(schema, "schema", 1_048_576);
        dialect = Objects.requireNonNull(dialect, "dialect");
    }

    /**
     * Creates a Draft 2020-12 output contract.
     *
     * @param name stable schema name exposed to the provider
     * @param description optional provider-visible guidance
     * @param schema lossless JSON Schema document
     */
    public JsonOutputSchema(String name, String description, String schema) {
        this(name, description, schema, JsonSchemaDialect.DRAFT_2020_12);
    }

    /**
     * Creates a Draft 2020-12 output contract without a description.
     *
     * @param name stable schema name exposed to the provider
     * @param schema lossless JSON Schema document
     * @return the validated output contract
     */
    public static JsonOutputSchema of(String name, String schema) {
        return new JsonOutputSchema(name, "", schema);
    }

    @Override
    public String toString() {
        return "JsonOutputSchema[name=" + name + ", dialect=" + dialect + ", descriptionChars=" + description.length()
                + ", schemaChars=" + schema.length() + ']';
    }
}
