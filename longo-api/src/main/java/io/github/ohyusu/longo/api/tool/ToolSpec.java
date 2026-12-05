package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import java.util.Objects;
import java.util.Optional;

/**
 * Growth-safe provider-facing declaration of one Tool.
 */
public final class ToolSpec {
    private final String name;
    private final String description;
    private final ToolInputContract inputContract;
    private final JsonSchemaDialect outputSchemaDialect;
    private final Optional<String> outputJsonSchema;

    private ToolSpec(Builder builder) {
        this.name = ApiValues.requireText(builder.name, "name", 128);
        if (!name.matches("[A-Za-z][A-Za-z0-9_.-]*")) {
            throw new IllegalArgumentException("Invalid tool name: " + name);
        }
        this.description = ApiValues.requireText(builder.description, "description", 8_192);
        this.outputSchemaDialect = Objects.requireNonNull(builder.schemaDialect, "schemaDialect");
        this.inputContract = builder.inputContract == null
                ? ToolInputContract.jsonSchema(builder.inputJsonSchema, outputSchemaDialect)
                : builder.inputContract;
        this.outputJsonSchema = Optional
            .ofNullable(builder.outputJsonSchema)
            .map(value -> ApiValues.requireNonBlankContent(value, "outputJsonSchema", 1_048_576));
    }

    /**
     * Returns a new provider declaration builder.
     *
     * @param name stable provider-visible name
     * @return new declaration builder
     */
    public static Builder builder(String name) {
        return new Builder(name);
    }

    /**
     * {@return stable provider-visible name}
     */
    public String name() {
        return name;
    }

    /**
     * {@return provider-visible usage description}
     */
    public String description() {
        return description;
    }

    /**
     * {@return exact Provider-visible input contract}
     */
    public ToolInputContract inputContract() {
        return inputContract;
    }

    /**
     * {@return dialect governing an optional JSON output schema}
     */
    public JsonSchemaDialect outputSchemaDialect() {
        return outputSchemaDialect;
    }

    /**
     * {@return optional successful-result JSON Schema}
     */
    public Optional<String> outputJsonSchema() {
        return outputJsonSchema;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ToolSpec that)) {
            return false;
        }
        return name.equals(that.name) && description.equals(that.description)
                && inputContract.equals(that.inputContract) && outputSchemaDialect.equals(that.outputSchemaDialect)
                && outputJsonSchema.equals(that.outputJsonSchema);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, description, inputContract, outputSchemaDialect, outputJsonSchema);
    }

    @Override
    public String toString() {
        return "ToolSpec[name=" + name + ", input=" + inputContract.getClass().getSimpleName()
                + ", outputSchemaDialect=" + outputSchemaDialect + ", descriptionChars=" + description.length()
                + ", outputSchema=" + outputJsonSchema.isPresent() + ']';
    }

    /**
     * Provider-only builder; it intentionally has no policy or recovery fields.
     */
    public static final class Builder {
        private final String name;
        private String description;
        private String inputJsonSchema = "{\"type\":\"object\"}";
        private JsonSchemaDialect schemaDialect = JsonSchemaDialect.DRAFT_2020_12;
        private ToolInputContract inputContract;
        private String outputJsonSchema;

        private Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        /**
         * Sets the provider-visible usage guidance.
         *
         * @param value provider-visible usage guidance
         * @return this builder
         */
        public Builder description(String value) {
            this.description = value;
            return this;
        }

        /**
         * Sets the exact input JSON Schema.
         *
         * @param value exact input JSON Schema
         * @return this builder
         */
        public Builder inputSchema(String value) {
            this.inputJsonSchema = value;
            this.inputContract = null;
            return this;
        }

        /**
         * Selects an exact JSON or free-form input contract.
         *
         * @param value Provider-visible input contract
         * @return this builder
         */
        public Builder inputContract(ToolInputContract value) {
            this.inputContract = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the open JSON Schema dialect identity.
         *
         * @param value open JSON Schema dialect identity
         * @return this builder
         */
        public Builder schemaDialect(JsonSchemaDialect value) {
            this.schemaDialect = value;
            return this;
        }

        /**
         * Sets the successful-result JSON Schema.
         *
         * @param value successful-result JSON Schema
         * @return this builder
         */
        public Builder outputSchema(String value) {
            this.outputJsonSchema = value;
            return this;
        }

        /**
         * {@return immutable validated provider declaration}
         */
        public ToolSpec build() {
            return new ToolSpec(this);
        }
    }
}
