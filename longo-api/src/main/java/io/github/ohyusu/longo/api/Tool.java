package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolHandler;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/**
 * Exact executable Tool binding with only the causal facts owned by Kernel.
 */
public final class Tool {
    private static final Duration MAX_TIMEOUT = Duration.ofHours(1);
    private final ToolSpec spec;
    private final EffectKind effectKind;
    private final Duration timeout;
    private final boolean completesRun;
    private final ToolHandler handler;

    /**
     * Binds a provider declaration to one exact executable handler.
     *
     * @param spec provider-facing declaration
     * @param effectKind explicit causal mutation classification
     * @param timeout cooperative attempt timeout
     * @param handler exact host-side implementation
     */
    public Tool(ToolSpec spec, EffectKind effectKind, Duration timeout, ToolHandler handler) {
        this(spec, effectKind, timeout, false, handler);
    }

    /**
     * Binds a provider declaration to one exact executable handler and lifecycle.
     *
     * @param spec provider-facing declaration
     * @param effectKind explicit causal mutation classification
     * @param timeout cooperative attempt timeout
     * @param completesRun whether a committed successful result completes the run
     * @param handler exact host-side implementation
     */
    private Tool(ToolSpec spec, EffectKind effectKind, Duration timeout, boolean completesRun, ToolHandler handler) {
        this.spec = Objects.requireNonNull(spec, "spec");
        this.effectKind = Objects.requireNonNull(effectKind, "effectKind");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("timeout must be in the interval (PT0S, PT1H]");
        }
        this.completesRun = completesRun;
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    /**
     * Returns a new exact Tool builder.
     *
     * @param name provider-visible Tool name
     * @return new builder
     */
    public static Builder builder(String name) {
        return new Builder(name);
    }

    /**
     * {@return provider-facing declaration without Host authority fields}
     */
    public ToolSpec spec() {
        return spec;
    }

    /**
     * {@return READ_ONLY or WRITE causal classification}
     */
    public EffectKind effectKind() {
        return effectKind;
    }

    /**
     * {@return cooperative attempt timeout bounded by the run deadline}
     */
    public Duration timeout() {
        return timeout;
    }

    /**
     * A successful, admitted text-only result closes the Run at this Tool's
     * explicit boundary. STOP and UNKNOWN retain their ordinary semantics.
     * This boundary does not request a model final answer or invoke its
     * finalization gate or Agent output schema.
     *
     * @return whether a committed successful result is an explicit completion boundary
     */
    public boolean completesRun() {
        return completesRun;
    }

    /**
     * {@return exact executable handler}
     */
    public ToolHandler handler() {
        return handler;
    }

    /**
     * Builder for provider declaration plus the exact executable binding.
     */
    public static final class Builder {
        private final String name;
        private String description;
        private String inputJsonSchema = "{\"type\":\"object\"}";
        private ToolInputContract inputContract;
        private JsonSchemaDialect schemaDialect = JsonSchemaDialect.DRAFT_2020_12;
        private String outputJsonSchema;
        private EffectKind effectKind;
        private Duration timeout = Duration.ofSeconds(30);
        private boolean completesRun;
        private ToolHandler handler;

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
         * Sets the schema dialect shared by input and output.
         *
         * @param value schema dialect shared by input and output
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
         * Sets the explicit causal mutation classification.
         *
         * @param value explicit causal mutation classification
         * @return this builder
         */
        public Builder effect(EffectKind value) {
            this.effectKind = value;
            return this;
        }

        /**
         * Sets the cooperative per-attempt timeout.
         *
         * @param value cooperative per-attempt timeout
         * @return this builder
         */
        public Builder timeout(Duration value) {
            this.timeout = value;
            return this;
        }

        /**
         * Marks a successful result as an explicit run-completion boundary. Failed and UNKNOWN
         * results retain their ordinary fail-closed semantics. The final answer must be text-only;
         * an unsupported completion payload is retained as evidence and stops the Run with a
         * classified Tool failure. This explicit boundary bypasses model finalization and the
         * Agent's final output schema, while the Tool's own output schema is still enforced.
         *
         * @return this builder
         */
        public Builder completesRun() {
            this.completesRun = true;
            return this;
        }

        /**
         * Sets the exact asynchronous handler.
         *
         * @param value exact asynchronous handler
         * @return this builder
         */
        public Builder handler(ToolHandler value) {
            this.handler = value;
            return this;
        }

        /**
         * Binds a synchronous handler and exposes its result or failure through a completion stage.
         *
         * @param value intentionally synchronous handler
         * @return this builder
         */
        public Builder synchronous(BiFunction<ToolInvocation, ToolExecutionContext, ToolResult> value) {
            Objects.requireNonNull(value, "value");
            this.handler = (invocation, context) -> {
                try {
                    return CompletableFuture.completedFuture(value.apply(invocation, context));
                } catch (RuntimeException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            };
            return this;
        }

        /**
         * {@return validated immutable exact executable binding}
         */
        public Tool build() {
            if (effectKind == null) {
                throw new IllegalStateException("Tool effect must be declared explicitly: " + name);
            }
            ToolSpec.Builder declaration = ToolSpec
                .builder(name)
                .description(description)
                .schemaDialect(schemaDialect);
            if (inputContract == null) {
                declaration.inputSchema(inputJsonSchema);
            } else {
                declaration.inputContract(inputContract);
            }
            if (outputJsonSchema != null) {
                declaration.outputSchema(outputJsonSchema);
            }
            return new Tool(declaration.build(), effectKind, timeout, completesRun,
                    Objects.requireNonNull(handler, "handler"));
        }
    }
}
