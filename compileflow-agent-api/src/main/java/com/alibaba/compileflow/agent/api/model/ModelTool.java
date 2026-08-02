package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Tool definition exposed to a model for one provider turn. */
public record ModelTool(
        String name,
        String description,
        String inputJsonSchema,
        JsonSchemaDialect schemaDialect,
        Optional<String> outputJsonSchema,
        Map<String, String> metadata) {

    public ModelTool {
        name = AgentApiValues.requireText(name, "name", 128);
        description = AgentApiValues.requireText(
                description, "description", 8_192);
        inputJsonSchema = AgentApiValues.requireContent(
                inputJsonSchema, "inputJsonSchema", 1_048_576);
        schemaDialect = Objects.requireNonNull(
                schemaDialect, "schemaDialect");
        outputJsonSchema = Objects.requireNonNull(
                outputJsonSchema, "outputJsonSchema")
                .map(value -> AgentApiValues.requireText(
                        value, "outputJsonSchema", 1_048_576));
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
    }

    /** Creates a model-visible tool with no output schema. */
    public ModelTool(
            String name,
            String description,
            String inputJsonSchema,
            JsonSchemaDialect schemaDialect,
            Map<String, String> metadata) {
        this(
                name,
                description,
                inputJsonSchema,
                schemaDialect,
                Optional.empty(),
                metadata);
    }

    /** Creates a Draft 2020-12 model-visible tool definition. */
    public ModelTool(
            String name,
            String description,
            String inputJsonSchema,
            Map<String, String> metadata) {
        this(
                name,
                description,
                inputJsonSchema,
                JsonSchemaDialect.DRAFT_2020_12,
                Optional.empty(),
                metadata);
    }
}
