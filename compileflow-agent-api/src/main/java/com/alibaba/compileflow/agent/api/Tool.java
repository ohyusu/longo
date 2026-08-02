package com.alibaba.compileflow.agent.api;

import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolExecutionContext;
import com.alibaba.compileflow.agent.api.tool.ToolHandler;
import com.alibaba.compileflow.agent.api.tool.ToolInvocation;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * Concise facade for binding a tool without hiding its effect semantics.
 * The default is a pure, recomputable operation; external reads and writes
 * must be selected explicitly through
 * {@link Builder#effect(EffectDescriptor)}.
 */
public final class Tool {

    private final ToolSpec spec;
    private final ToolHandler handler;

    /** Bind an existing portable specification to a host handler. */
    public Tool(ToolSpec spec, ToolHandler handler) {
        this.spec = Objects.requireNonNull(spec, "spec");
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    /** Serializable declaration advertised to models and governance. */
    public ToolSpec spec() {
        return spec;
    }

    /** Host-side executable binding. */
    public ToolHandler handler() {
        return handler;
    }

    /** Fluent builder for a portable declaration plus host-side handler. */
    public static final class Builder {

        private final String name;
        private String description;
        private String inputJsonSchema = "{\"type\":\"object\"}";
        private JsonSchemaDialect schemaDialect =
                JsonSchemaDialect.DRAFT_2020_12;
        private Optional<String> outputJsonSchema = Optional.empty();
        private EffectDescriptor effect = Effects.pure();
        private final Set<String> capabilities = new LinkedHashSet<>();
        private final Map<String, String> metadata = new LinkedHashMap<>();
        private ToolHandler handler;

        private Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public Builder description(String value) {
            this.description = value;
            return this;
        }

        public Builder inputSchema(String jsonSchema) {
            this.inputJsonSchema = jsonSchema;
            return this;
        }

        /** Sets the dialect shared by this tool's input and output schemas. */
        public Builder schemaDialect(JsonSchemaDialect value) {
            this.schemaDialect = Objects.requireNonNull(value, "value");
            return this;
        }

        /** Declares the structured JSON contract for successful results. */
        public Builder outputSchema(String jsonSchema) {
            this.outputJsonSchema = Optional.of(
                    Objects.requireNonNull(jsonSchema, "jsonSchema"));
            return this;
        }

        public Builder effect(EffectDescriptor value) {
            this.effect = value;
            return this;
        }

        public Builder requires(String capability) {
            this.capabilities.add(Objects.requireNonNull(
                    capability, "capability"));
            return this;
        }

        public Builder metadata(String key, String value) {
            this.metadata.put(
                    Objects.requireNonNull(key, "key"),
                    Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder handler(ToolHandler value) {
            this.handler = value;
            return this;
        }

        /**
         * Bind an intentionally synchronous handler. Hosts should use
         * {@link #handler(ToolHandler)} for non-blocking I/O.
         */
        public Builder synchronous(
                BiFunction<ToolInvocation, ToolExecutionContext, ToolResult> value) {
            Objects.requireNonNull(value, "value");
            this.handler = (invocation, context) -> {
                try {
                    return CompletableFuture.completedFuture(
                            value.apply(invocation, context));
                } catch (RuntimeException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            };
            return this;
        }

        public Tool build() {
            return new Tool(
                    new ToolSpec(
                            name,
                            description,
                            inputJsonSchema,
                            schemaDialect,
                            outputJsonSchema,
                            effect,
                            capabilities,
                            metadata),
                    Objects.requireNonNull(handler, "handler"));
        }
    }
}
