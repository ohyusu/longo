package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Objects;
import java.util.Optional;

/**
 * Explicit failure from a model adapter. UNKNOWN is a first-class outcome and
 * must not be silently converted into an ordinary retry because doing so can
 * duplicate cost and produce a different continuation.
 */
public final class ModelExecutionException extends RuntimeException {

    private final ModelFailureKind kind;
    private final String errorCode;
    private final Optional<String> providerResponseId;

    public ModelExecutionException(
            ModelFailureKind kind,
            String errorCode,
            String message) {
        this(kind, errorCode, message, null, Optional.empty());
    }

    public ModelExecutionException(
            ModelFailureKind kind,
            String errorCode,
            String message,
            Throwable cause,
            Optional<String> providerResponseId) {
        super(AgentApiValues.requireText(message, "message", 2_048), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.errorCode = AgentApiValues.requireText(
                errorCode, "errorCode", 128);
        Objects.requireNonNull(providerResponseId, "providerResponseId");
        this.providerResponseId = providerResponseId.map(value ->
                AgentApiValues.requireText(
                        value, "providerResponseId", 512));
    }

    public ModelFailureKind kind() {
        return kind;
    }

    public String errorCode() {
        return errorCode;
    }

    public Optional<String> providerResponseId() {
        return providerResponseId;
    }
}
