package com.alibaba.compileflow.agent.api.tool;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Collections;
import java.util.TreeSet;

/** Serializable declaration of one tool. */
public record ToolSpec(
        String name,
        String description,
        String inputJsonSchema,
        JsonSchemaDialect schemaDialect,
        Optional<String> outputJsonSchema,
        EffectDescriptor effect,
        Set<String> requiredCapabilities,
        Map<String, String> metadata) {

    public ToolSpec {
        name = AgentApiValues.requireText(name, "name", 128);
        if (!name.matches("[A-Za-z][A-Za-z0-9_.-]*")) {
            throw new IllegalArgumentException("Invalid tool name: " + name);
        }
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
        effect = Objects.requireNonNull(effect, "effect");
        Objects.requireNonNull(requiredCapabilities, "requiredCapabilities");
        if (requiredCapabilities.size() > 256) {
            throw new IllegalArgumentException(
                    "requiredCapabilities must not exceed 256 entries");
        }
        TreeSet<String> capabilities = new TreeSet<>();
        for (String capability : requiredCapabilities) {
            capabilities.add(AgentApiValues.requireText(
                    capability, "requiredCapability", 256));
        }
        requiredCapabilities = Collections.unmodifiableSet(capabilities);
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
    }

    /** Creates a Draft 2020-12 input-only tool contract. */
    public ToolSpec(
            String name,
            String description,
            String inputJsonSchema,
            EffectDescriptor effect,
            Set<String> requiredCapabilities,
            Map<String, String> metadata) {
        this(
                name,
                description,
                inputJsonSchema,
                JsonSchemaDialect.DRAFT_2020_12,
                Optional.empty(),
                effect,
                requiredCapabilities,
                metadata);
    }
}
