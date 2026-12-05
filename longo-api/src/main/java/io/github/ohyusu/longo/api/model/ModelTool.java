package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;
import java.util.Optional;

/**
 * Tool definition exposed to a model for one provider turn.
 *
 * @param name stable tool name understood by the runtime
 * @param description provider-visible usage guidance
 * @param inputContract exact JSON or free-form input contract
 * @param outputSchemaDialect dialect governing an optional output schema
 * @param outputJsonSchema optional lossless output schema JSON
 */
public record ModelTool(String name, String description, ToolInputContract inputContract,
        JsonSchemaDialect outputSchemaDialect, Optional<String> outputJsonSchema) {
    /**
     * Validates one exact provider-visible schema declaration.
     *
     * @param name stable tool name understood by the runtime
     * @param description provider-visible usage guidance
     * @param inputContract exact JSON or free-form input contract
     * @param outputSchemaDialect dialect governing an optional output schema
     * @param outputJsonSchema optional lossless output schema JSON
     */
    public ModelTool {
        name = ApiValues.requireText(name, "name", 128);
        description = ApiValues.requireText(description, "description", 8_192);
        inputContract = Objects.requireNonNull(inputContract, "inputContract");
        outputSchemaDialect = Objects.requireNonNull(outputSchemaDialect, "outputSchemaDialect");
        outputJsonSchema = Objects
            .requireNonNull(outputJsonSchema, "outputJsonSchema")
            .map(value -> ApiValues.requireNonBlankContent(value, "outputJsonSchema", 1_048_576));
    }

    /**
     * Creates the single provider-visible projection of an Agent tool.
     * Execution, policy and recovery facts remain Host concerns.
     *
     * @param spec authoritative tool declaration
     * @return immutable provider-visible tool contract
     */
    public static ModelTool from(ToolSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return new ModelTool(spec.name(), spec.description(), spec.inputContract(), spec.outputSchemaDialect(),
                spec.outputJsonSchema());
    }

    /**
     * Creates a model-visible tool with no output schema.
     *
     * @param name stable tool name understood by the runtime
     * @param description provider-visible usage guidance
     * @param inputJsonSchema lossless input schema JSON
     * @param schemaDialect dialect governing the input schema
     */
    public ModelTool(String name, String description, String inputJsonSchema, JsonSchemaDialect schemaDialect) {
        this(name, description, ToolInputContract.jsonSchema(inputJsonSchema, schemaDialect), schemaDialect,
                Optional.empty());
    }

    /**
     * Creates a Draft 2020-12 model-visible tool definition.
     *
     * @param name stable tool name understood by the runtime
     * @param description provider-visible usage guidance
     * @param inputJsonSchema lossless Draft 2020-12 input schema JSON
     */
    public ModelTool(String name, String description, String inputJsonSchema) {
        this(name, description, inputJsonSchema, JsonSchemaDialect.DRAFT_2020_12);
    }

    @Override
    public String toString() {
        return "ModelTool[name=" + name + ", input=" + inputContract.getClass().getSimpleName()
                + ", outputSchemaDialect=" + outputSchemaDialect + ", descriptionChars=" + description.length()
                + ", outputSchema=" + outputJsonSchema.isPresent() + ']';
    }
}
