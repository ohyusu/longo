package io.github.ohyusu.longo.core.causal;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import java.util.Objects;
import java.util.Optional;

/**
 * One pure owner of Provider-observation semantics shared by the loop runner and Durable execution.
 *
 * <p>The reducer accounts every observed response before deciding whether it may enter the
 * transcript. It performs no I/O and deliberately leaves cancellation linearization and durable
 * commits to its caller.</p>
 */
public final class AgentCausalReducer {
    private AgentCausalReducer() {
    }

    /**
     * Reduces one exact Provider observation without dispatching subsequent work.
     *
     * @param agent immutable Agent definition
     * @param state state awaiting the Provider response
     * @param response exact Provider observation
     * @param limits run budgets
     * @param jsonSchemas offline schema validator
     * @return the deterministic transition selected for the observation
     */
    public static ProviderTransition reduce(Agent agent, AgentLoopState state, ModelResponse response, RunLimits limits,
            OfflineJsonSchemaValidator jsonSchemas) {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(jsonSchemas, "jsonSchemas");

        AgentLoopState.RecordedResponse recorded = state.recordProviderResponse(response);
        AgentLoopState.AccountedResponse accounted;
        try {
            accounted = recorded.accountOutput(limits);
        } catch (AgentLoopState.Failure rejected) {
            return rejected(recorded.usageAccounted(), rejected);
        }
        try {
            accounted.enforceBudget(limits);
        } catch (AgentLoopState.Failure rejected) {
            return rejected(accounted.state(), rejected);
        }

        ModelResponseStatus status = accounted.response().status();
        if (!accounted.response().message().toolCalls().isEmpty()) {
            if (status == ModelResponseStatus.REJECTED || status == ModelResponseStatus.UNKNOWN) {
                return new Rejected(accounted.state(), RunTermination.MODEL_FAILURE,
                        FinalAdmission.statusReasonCode(status),
                        "Provider returned non-executable response status " + status, Optional.empty());
            }
            try {
                AgentLoopState next = accounted.admit().reserveToolCalls(limits);
                return new ToolBatch(accounted.state(), next, status);
            } catch (AgentLoopState.Failure rejected) {
                return rejected(accounted.state(), rejected);
            }
        }

        try {
            return new FinalCandidate(accounted.state(), FinalAdmission.validate(agent, accounted, jsonSchemas));
        } catch (FinalAdmission.Rejected rejected) {
            return new Rejected(accounted.state(), RunTermination.MODEL_FAILURE, rejected.reasonCode(),
                    safeMessage(rejected), rejected.schemaName());
        }
    }

    private static Rejected rejected(AgentLoopState state, AgentLoopState.Failure failure) {
        return new Rejected(state, failure.termination(), failure.reasonCode(), safeMessage(failure), Optional.empty());
    }

    private static String safeMessage(RuntimeException failure) {
        return failure.getMessage() == null || failure.getMessage().isBlank()
                ? failure.getClass().getSimpleName()
                : failure.getMessage();
    }

    /**
     * Result of observing a Provider response before the caller linearizes later work.
     */
    public sealed interface ProviderTransition permits ToolBatch, FinalCandidate, Rejected {
        /**
         * State containing observed usage and output accounting, but no admitted response.
         *
         * @return the observation-accounted state
         */
        AgentLoopState observedState();
    }

    /**
     * An admitted, fully reserved Tool batch. INCOMPLETE batches must be closed without dispatch.
     *
     * @param observedState observation-accounted state before admission
     * @param nextState state containing the admitted and reserved Tool batch
     * @param status Provider completion status
     */
    public record ToolBatch(AgentLoopState observedState, AgentLoopState nextState, ModelResponseStatus status)
            implements ProviderTransition {
        /**
         * Validates an admitted Tool batch transition.
         *
         * @param observedState observation-accounted state before admission
         * @param nextState state containing the admitted and reserved Tool batch
         * @param status Provider completion status
         */
        public ToolBatch {
            observedState = Objects.requireNonNull(observedState, "observedState");
            nextState = Objects.requireNonNull(nextState, "nextState");
            status = Objects.requireNonNull(status, "status");
            if (status != ModelResponseStatus.COMPLETE && status != ModelResponseStatus.INCOMPLETE) {
                throw new IllegalArgumentException("Tool batch status must be COMPLETE or INCOMPLETE");
            }
        }

        /**
         * Whether the batch is transcript evidence only and must never dispatch Tools.
         *
         * @return {@code true} when the Provider truncated the batch
         */
        public boolean truncated() {
            return status == ModelResponseStatus.INCOMPLETE;
        }
    }

    /**
     * A validated final response awaiting Host finalization and control linearization.
     *
     * @param observedState observation-accounted state before admission
     * @param candidate validated final candidate
     */
    public record FinalCandidate(AgentLoopState observedState, FinalAdmission.Candidate candidate)
            implements ProviderTransition {
        /**
         * Validates a candidate-final transition.
         *
         * @param observedState observation-accounted state before admission
         * @param candidate validated final candidate
         */
        public FinalCandidate {
            observedState = Objects.requireNonNull(observedState, "observedState");
            candidate = Objects.requireNonNull(candidate, "candidate");
        }
    }

    /**
     * Deterministic terminal rejection that never admits the Provider message.
     *
     * @param observedState observation-accounted state
     * @param termination terminal classification
     * @param reasonCode stable failure code
     * @param message safe failure detail
     * @param schemaName optional rejected output-schema name
     */
    public record Rejected(AgentLoopState observedState, RunTermination termination, String reasonCode, String message,
            Optional<String> schemaName) implements ProviderTransition {
        /**
         * Validates a deterministic rejected transition.
         *
         * @param observedState observation-accounted state
         * @param termination terminal classification
         * @param reasonCode stable failure code
         * @param message safe failure detail
         * @param schemaName optional rejected output-schema name
         */
        public Rejected {
            observedState = Objects.requireNonNull(observedState, "observedState");
            termination = Objects.requireNonNull(termination, "termination");
            reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
            message = Objects.requireNonNull(message, "message");
            schemaName = Objects.requireNonNull(schemaName, "schemaName");
        }
    }
}
