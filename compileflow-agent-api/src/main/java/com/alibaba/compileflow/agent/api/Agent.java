package com.alibaba.compileflow.agent.api;

import com.alibaba.compileflow.agent.api.identity.AgentId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.JsonOutputSchema;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable executable agent definition and its concise builder. */
public final class Agent {

    private static final int MAX_TOOLS = 4_096;

    private final AgentId id;
    private final String version;
    private final String instructions;
    private final AgentModel model;
    private final String modelId;
    private final ModelCapabilities modelCapabilities;
    private final Map<String, Tool> tools;
    private final RunBudget budget;
    private final Optional<JsonOutputSchema> outputSchema;
    private final Map<String, Object> modelOptions;
    private final Map<String, String> metadata;

    private Agent(Builder builder) {
        this.id = Objects.requireNonNull(builder.id, "id");
        this.version = AgentApiValues.requireText(
                builder.version, "version", 128);
        this.instructions = AgentApiValues.requireText(
                builder.instructions, "instructions", 1_048_576);
        this.model = Objects.requireNonNull(builder.model, "model");
        this.modelId = AgentApiValues.requireText(
                model.id(), "model.id", 256);
        this.modelCapabilities = Objects.requireNonNull(
                model.capabilities(), "model.capabilities");
        this.budget = Objects.requireNonNull(builder.budget, "budget");
        this.outputSchema = Optional.ofNullable(builder.outputSchema);
        this.modelOptions = AgentApiValues.immutableOptions(
                builder.modelOptions, "modelOptions");
        this.metadata = AgentApiValues.immutableStringMap(
                builder.metadata, "metadata");

        LinkedHashMap<String, Tool> indexed = new LinkedHashMap<>();
        if (builder.tools.size() > MAX_TOOLS) {
            throw new IllegalArgumentException(
                    "Agent must declare at most 4096 tools");
        }
        for (Tool tool : builder.tools) {
            Objects.requireNonNull(tool, "tool");
            Tool previous = indexed.putIfAbsent(tool.spec().name(), tool);
            if (previous != null) {
                throw new IllegalArgumentException(
                        "Duplicate tool name: " + tool.spec().name());
            }
        }
        if (!indexed.isEmpty() && !modelCapabilities.toolCalling()) {
            throw new IllegalArgumentException(
                    "Model '" + modelId + "' does not support tool calling");
        }
        if (outputSchema.isPresent()
                && !modelCapabilities.structuredOutput()) {
            throw new IllegalArgumentException(
                    "Model '" + modelId
                            + "' does not support structured output");
        }
        this.tools = Collections.unmodifiableMap(
                new LinkedHashMap<>(indexed));
    }

    /** @return a new agent builder with safe defaults */
    public static Builder builder() {
        return new Builder();
    }

    /** @return the stable logical agent identity */
    public AgentId id() {
        return id;
    }

    /** @return the application-controlled agent definition version */
    public String version() {
        return version;
    }

    /** @return the immutable system instructions */
    public String instructions() {
        return instructions;
    }

    /** @return the executable model binding */
    public AgentModel model() {
        return model;
    }

    /** @return the model identity captured when this agent was built */
    public String modelId() {
        return modelId;
    }

    /** @return the provider capabilities captured when this agent was built */
    public ModelCapabilities modelCapabilities() {
        return modelCapabilities;
    }

    /** @return tools in their declaration order */
    public List<Tool> tools() {
        return List.copyOf(tools.values());
    }

    /**
     * Looks up a tool by its provider-visible name.
     *
     * @param name exact tool name
     * @return the bound tool, if present
     */
    public Optional<Tool> findTool(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /** @return hard limits for one run */
    public RunBudget budget() {
        return budget;
    }

    /** @return the optional final JSON contract advertised to the model */
    public Optional<JsonOutputSchema> outputSchema() {
        return outputSchema;
    }

    /** @return deeply immutable provider-neutral model options */
    public Map<String, Object> modelOptions() {
        return modelOptions;
    }

    /** @return immutable application metadata for this definition */
    public Map<String, String> metadata() {
        return metadata;
    }

    /** Builder with safe defaults and no container or global registry. */
    public static final class Builder {

        private AgentId id;
        private String version = "0.1.0";
        private String instructions;
        private AgentModel model;
        private final List<Tool> tools = new ArrayList<>();
        private RunBudget budget = RunBudget.defaults();
        private JsonOutputSchema outputSchema;
        private Map<String, Object> modelOptions = Map.of();
        private Map<String, String> metadata = Map.of();

        private Builder() {
        }

        /**
         * Sets the logical identity.
         *
         * @param value validated identity text
         * @return this builder
         */
        public Builder id(String value) {
            this.id = AgentId.of(value);
            return this;
        }

        /**
         * Sets the logical identity.
         *
         * @param value validated identity
         * @return this builder
         */
        public Builder id(AgentId value) {
            this.id = value;
            return this;
        }

        /**
         * Sets the application-controlled definition version.
         *
         * @param value non-blank version
         * @return this builder
         */
        public Builder version(String value) {
            this.version = value;
            return this;
        }

        /**
         * Sets the system instructions.
         *
         * @param value non-blank instructions
         * @return this builder
         */
        public Builder instructions(String value) {
            this.instructions = value;
            return this;
        }

        /**
         * Binds the model used for every provider turn.
         *
         * @param value model adapter
         * @return this builder
         */
        public Builder model(AgentModel value) {
            this.model = value;
            return this;
        }

        /**
         * Adds one tool in declaration order.
         *
         * @param value executable tool binding
         * @return this builder
         */
        public Builder tool(Tool value) {
            this.tools.add(value);
            return this;
        }

        /**
         * Adds tools in iteration order.
         *
         * @param values executable tool bindings
         * @return this builder
         */
        public Builder tools(Collection<Tool> values) {
            this.tools.addAll(Objects.requireNonNull(values, "values"));
            return this;
        }

        /**
         * Replaces the default run budget.
         *
         * @param value hard run limits
         * @return this builder
         */
        public Builder budget(RunBudget value) {
            this.budget = value;
            return this;
        }

        /**
         * Sets the optional final output contract.
         *
         * @param value JSON output contract
         * @return this builder
         */
        public Builder outputSchema(JsonOutputSchema value) {
            this.outputSchema = value;
            return this;
        }

        /**
         * Sets the optional final output contract.
         *
         * @param name schema identity
         * @param jsonSchema JSON Schema document
         * @return this builder
         */
        public Builder outputSchema(String name, String jsonSchema) {
            return outputSchema(JsonOutputSchema.of(name, jsonSchema));
        }

        /**
         * Sets provider-neutral model options using JSON-like values.
         *
         * @param values model option map
         * @return this builder
         */
        public Builder modelOptions(Map<String, Object> values) {
            this.modelOptions = values;
            return this;
        }

        /**
         * Sets application metadata for the definition.
         *
         * @param values metadata map
         * @return this builder
         */
        public Builder metadata(Map<String, String> values) {
            this.metadata = values;
            return this;
        }

        /** @return a validated immutable agent definition */
        public Agent build() {
            return new Agent(this);
        }
    }
}
