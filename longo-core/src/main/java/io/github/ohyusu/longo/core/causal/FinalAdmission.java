package io.github.ohyusu.longo.core.causal;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import java.util.Objects;
import java.util.Optional;

/**
 * Shared trust boundary between a provider candidate and authoritative Agent
 * state. Validation creates the only value that can admit a final response;
 * host-owned final admission runs while that value is still only a candidate.
 */
public final class FinalAdmission {
    private FinalAdmission() {
    }

    /**
     * Validates one final candidate without changing loop state.
     *
     * @param agent exact Agent output contract
     * @param accounted provider response with usage and output already counted
     * @param jsonSchemas offline schema validator
     * @return validated candidate that may be admitted by the final gate
     * @throws Rejected when the final candidate violates its output contract
     */
    public static Candidate validate(Agent agent, AgentLoopState.AccountedResponse accounted,
            OfflineJsonSchemaValidator jsonSchemas) {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(accounted, "accounted");
        Objects.requireNonNull(jsonSchemas, "jsonSchemas");
        AgentMessage message = accounted.response().message();
        if (!message.toolCalls().isEmpty()) {
            throw new IllegalArgumentException("Final admission requires a response without Tool calls");
        }
        if (accounted.response().status() != ModelResponseStatus.COMPLETE) {
            throw new Rejected(statusReasonCode(accounted.response().status()), Optional.empty(),
                    "Provider response status " + accounted.response().status() + " cannot be admitted as a final answer");
        }
        long characters = 0;
        for (MessageContent part : message.content()) {
            if (!(part instanceof MessageContent.Text text)) {
                throw new Rejected("model.final-output-non-text", Optional.empty(),
                        "A final response must contain text only; resource content is valid only in Provider-visible transcript turns");
            }
            characters += text.value().length();
        }
        if (characters > AgentResult.MAX_TEXT_CHARACTERS) {
            throw new Rejected("model.final-output-too-large", Optional.empty(),
                    "The final response exceeds the final text limit");
        }
        String text = message.requireTextOnly();
        Optional<JsonOutputSchema> contract = agent.outputSchema();
        if (contract.isEmpty()) {
            return new Candidate(accounted, message, text, Optional.empty());
        }
        JsonOutputSchema schema = contract.orElseThrow();
        OfflineJsonSchemaValidator.Validation validation = jsonSchemas.validateOutput(schema, text);
        if (!validation.valid()) {
            throw new Rejected("model.structured-output-invalid", Optional.of(schema.name()), validation.explanation());
        }
        return new Candidate(accounted, message, text, Optional.of(new StructuredOutput(schema.name(), text)));
    }

    /**
     * Returns the stable failure code for a non-complete response status.
     *
     * @param status non-complete Provider response status
     * @return stable failure code
     */
    public static String statusReasonCode(ModelResponseStatus status) {
        return switch (Objects.requireNonNull(status, "status")) {
            case COMPLETE -> throw new IllegalArgumentException("A complete response has no failure reason code");
            case INCOMPLETE -> "model.response-truncated";
            case REJECTED -> "model.response-rejected";
            case UNKNOWN -> "model.response-status-unknown";
        };
    }

    /**
     * A schema-validated final candidate that is not yet transcript state.
     */
    public static final class Candidate {
        private final AgentLoopState.AccountedResponse accounted;
        private final AgentMessage message;
        private final String text;
        private final Optional<StructuredOutput> structuredOutput;

        private Candidate(AgentLoopState.AccountedResponse accounted, AgentMessage message, String text,
                Optional<StructuredOutput> structuredOutput) {
            this.accounted = accounted;
            this.message = message;
            this.text = text;
            this.structuredOutput = structuredOutput;
        }

        /**
         * {@return exact assistant candidate evaluated by final admission}
         */
        public AgentMessage message() {
            return message;
        }

        /**
         * {@return exact lossless text projection validated before final persistence}
         */
        public String text() {
            return text;
        }

        /**
         * {@return validated structured result when the Agent declares one}
         */
        public Optional<StructuredOutput> structuredOutput() {
            return structuredOutput;
        }

        /**
         * {@return loop with the validated response admitted as final-pending}
         */
        public AgentLoopState admit() {
            return accounted.admit();
        }
    }

    /**
     * Deterministic rejection before the candidate becomes transcript state.
     */
    public static final class Rejected extends RuntimeException {
        /**
         * Stable final-admission rejection code.
         */
        private final String reasonCode;
        /**
         * Violated structured-output contract, when applicable.
         */
        private final Optional<String> schemaName;

        private Rejected(String reasonCode, Optional<String> schemaName, String message) {
            super(message);
            this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
            this.schemaName = Objects.requireNonNull(schemaName, "schemaName");
        }

        /**
         * {@return stable final-admission rejection code}
         */
        public String reasonCode() {
            return reasonCode;
        }

        /**
         * {@return violated structured-output contract, when applicable}
         */
        public Optional<String> schemaName() {
            return schemaName;
        }
    }
}
