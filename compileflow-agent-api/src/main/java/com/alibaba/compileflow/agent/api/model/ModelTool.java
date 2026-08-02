package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;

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

    /**
     * Creates the single provider-visible projection of an Agent tool.
     * Execution and recovery facts remain Runtime concerns; only the coarse
     * effect kind and risk are useful model hints.
     *
     * @param spec authoritative tool declaration
     * @return immutable provider-visible tool contract
     */
    public static ModelTool from(ToolSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return new ModelTool(
                spec.name(),
                spec.description(),
                spec.inputJsonSchema(),
                spec.schemaDialect(),
                spec.outputJsonSchema(),
                Map.of(
                        "effect.kind", spec.effect().kind().name(),
                        "effect.risk", spec.effect().risk().name()));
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
