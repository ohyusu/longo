package io.github.ohyusu.longo.api.management;

import java.util.Objects;
import java.util.Optional;

/**
 * Sanitized management failure. NOT_OBSERVED is not proof that a command can never be accepted.
 *
 * @param code sanitized failure classification
 * @param admissionKnowledge evidence available about command admission
 * @param commandKey original command key when it can be retained in the failure
 */
public record ManagementError(Code code, AdmissionKnowledge admissionKnowledge, Optional<String> commandKey) {
    /**
     * The only current wire schema for a sanitized management failure.
     */
    public static final String SCHEMA = "compileflow-agent.management-error/v1";

    /**
     * Closed management failure classifications; codes do not grant retry or execution authority.
     */
    public enum Code {
        /**
         * No authenticated management actor was established.
         */
        UNAUTHENTICATED,
        /**
         * The authenticated actor lacks permission for the requested operation.
         */
        FORBIDDEN,
        /**
         * The request does not satisfy the management input contract.
         */
        INVALID_REQUEST,
        /**
         * The request exceeds its declared size bound.
         */
        REQUEST_TOO_LARGE,
        /**
         * The request uses an unsupported representation.
         */
        UNSUPPORTED_MEDIA_TYPE,
        /**
         * The requested management resource was not found.
         */
        NOT_FOUND,
        /**
         * The lookup did not observe the command; later acceptance remains possible.
         */
        NOT_OBSERVED,
        /**
         * The original command key is already bound to a different intent.
         */
        KEY_INTENT_CONFLICT,
        /**
         * The expected policy revision does not match the current revision.
         */
        POLICY_REVISION_CONFLICT,
        /** The independent execution facet changed before this attempt. */
        EXECUTION_REVISION_CONFLICT,
        /** A different original command already permanently revoked this Release. */
        RELEASE_ALREADY_REVOKED,
        /**
         * The requested Release is unavailable for the operation.
         */
        RELEASE_UNAVAILABLE,
        /**
         * Available evidence does not determine whether the command was accepted.
         */
        OUTCOME_UNKNOWN,
        /**
         * The management service cannot currently complete the operation.
         */
        SERVICE_UNAVAILABLE,
        /**
         * Management facts fail a required integrity check.
         */
        INTEGRITY_FAILURE,
        /**
         * An internal failure is reported without exposing implementation details.
         */
        INTERNAL_ERROR
    }

    /**
     * Admission evidence attached to this failure, independent of a generic retry decision.
     */
    public enum AdmissionKnowledge {
        /**
         * This attempt did not accept the command; this is not a global nonexistence claim.
         */
        NOT_ACCEPTED_THIS_ATTEMPT,
        /**
         * Available evidence does not determine command admission.
         */
        UNKNOWN,
        /**
         * The lookup did not observe admission at its observation point.
         */
        NOT_OBSERVED
    }

    /**
     * Validates the failure code and its compatible admission knowledge.
     *
     * @param code sanitized failure classification
     * @param admissionKnowledge evidence available about command admission
     * @param commandKey original command key when available
     */
    public ManagementError {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(admissionKnowledge, "admissionKnowledge");
        commandKey = Objects.requireNonNull(commandKey, "commandKey").map(ManagementValues::commandKey);
        if ((code == Code.NOT_OBSERVED) != (admissionKnowledge == AdmissionKnowledge.NOT_OBSERVED)
                || code == Code.OUTCOME_UNKNOWN && admissionKnowledge != AdmissionKnowledge.UNKNOWN) {
            throw new IllegalArgumentException("Management failure knowledge contradicts its code");
        }
    }

    /**
     * Returns the wire schema for this management failure.
     *
     * @return management error schema identifier
     */
    public String schema() {
        return SCHEMA;
    }

    @Override
    public String toString() {
        return "ManagementError[redacted]";
    }
}
