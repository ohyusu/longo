package io.github.ohyusu.longo.core.model;

import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.util.List;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Host-bound, read-only evidence for an accounted model invocation.
 * Reading never dispatches or reserves an attempt. Empty means no accepted outcome
 * is available; it is not proof that the Provider was never called. Hosts may wrap
 * this role to enforce the same authorization and routing as the generation entry.
 */
public interface ModelAttemptEvidence {
    /**
     * Identifies the model whose invocation evidence this binding exposes.
     *
     * @return model identity used by this evidence binding
     */
    String modelId();

    /**
     * Exact execution scope of the generation entry whose evidence is read.
     *
     * @return optional non-secret execution binding digest
     */
    default Optional<String> modelExecutionScope() {
        return Optional.empty();
    }

    /**
     * Immutable accounting contract retained by this binding for its lifetime.
     *
     * @return accounting policy retained by this binding
     */
    ModelAttemptPolicy policy();

    /**
     * Reads accepted evidence without reserving or dispatching a physical attempt.
     *
     * @param request exact request binding whose accepted outcome is requested
     * @param context logical-call identity and runtime limits used to select matching evidence
     * @return accepted response or terminal failure evidence, or empty when none is available
     */
    Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context);

    /**
     * Reads complete original physical-attempt facts for an exact logical call without
     * reserving or dispatching. The implementation checks the request/model digest,
     * complete accounting policy, Run/call identities, attempt sequence and Run cost limit.
     * Usage observations remain separate: repeated charge versions must not be summed.
     * Empty means no current reservation; UNKNOWN and absent usage never mean zero cost.
     *
     * @param request exact original model request
     * @param context original logical-call context, not a derived physical-attempt context
     * @return immutable current original attempt facts
     * @throws UnsupportedOperationException when the original store cannot provide an atomic complete read
     */
    default List<ModelAttemptStore.AttemptEvidence> physicalAttempts(
            ModelRequest request, ModelCallContext context) {
        throw new UnsupportedOperationException("Physical model-attempt observation is unsupported");
    }

    /**
     * An immutable accepted result with its original persisted observation time.
     *
     * @param response accepted response, present exactly when no failure code is retained
     * @param failureCode accepted failure code, present exactly when no response is retained
     * @param observedAt original persisted observation time of the accepted outcome
     * @param providerResponseId separately retained Provider response identity, when available
     * @param usage separately retained usage with its reported flags preserved
     */
    record AcceptedOutcome(Optional<ModelResponse> response, Optional<String> failureCode, Instant observedAt,
            Optional<String> providerResponseId, ModelUsage usage) {
        /**
         * Creates an outcome without separate response identity or usage evidence.
         *
         * @param response accepted response, present exactly when no failure code is retained
         * @param failureCode accepted failure code, present exactly when no response is retained
         * @param observedAt original persisted observation time of the accepted outcome
         */
        public AcceptedOutcome(Optional<ModelResponse> response, Optional<String> failureCode, Instant observedAt) {
            this(response, failureCode, observedAt, Optional.empty(),
                    ModelUsage.unreported());
        }

        /**
         * Validates that exactly one response or failure code is retained.
         *
         * @param response accepted response, present exactly when no failure code is retained
         * @param failureCode accepted failure code, present exactly when no response is retained
         * @param observedAt original persisted observation time of the accepted outcome
         * @param providerResponseId separately retained Provider response identity, when available
         * @param usage separately retained usage with its reported flags preserved
         */
        public AcceptedOutcome {
            Objects.requireNonNull(response, "response");
            Objects.requireNonNull(failureCode, "failureCode");
            Objects.requireNonNull(observedAt, "observedAt");
            Objects.requireNonNull(providerResponseId, "providerResponseId");
            Objects.requireNonNull(usage, "usage");
            if (response.isPresent() == failureCode.isPresent()) {
                throw new IllegalArgumentException("Exactly one accepted outcome is required");
            }
        }
    }
}
