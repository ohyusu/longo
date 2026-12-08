package io.github.ohyusu.longo.harness.model;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact executable Model binding and provenance retained for one step.
 */
public final class ResolvedModel {
    private final ContributionIdentity provider;
    private final AgentModel model;
    private final String modelId;
    private final Optional<String> executionScope;
    private final ModelCapabilities capabilities;
    private final Optional<ModelAttemptEvidence> attemptEvidence;
    private final Optional<ModelAttemptPolicy> attemptPolicy;

    /**
     * Captures the model identity and capabilities at composition time.
     *
     * @param provider Host-controlled binding provenance
     * @param model executable model adapter
     */
    public ResolvedModel(ContributionIdentity provider, AgentModel model) {
        this(provider, model, model instanceof ModelAttemptEvidence evidence ? Optional.of(evidence) : Optional.empty());
    }

    /**
     * Binds the declared generation entry and its separately authorized evidence reader.
     *
     * @param provider Host-controlled binding provenance
     * @param model executable model adapter
     * @param attemptEvidence optional evidence reader with the same model identity
     */
    public ResolvedModel(ContributionIdentity provider, AgentModel model,
            Optional<ModelAttemptEvidence> attemptEvidence) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.model = Objects.requireNonNull(model, "model");
        this.modelId = requireModelId(model.id());
        this.executionScope = Objects.requireNonNull(model.executionScope(), "model.executionScope");
        executionScope.ifPresent(scope -> {
            if (!scope.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid model execution scope");
        });
        this.capabilities = Objects.requireNonNull(model.capabilities(), "model.capabilities");
        this.attemptEvidence = Objects.requireNonNull(attemptEvidence, "attemptEvidence");
        this.attemptPolicy = attemptEvidence.map(evidence -> {
            if (!modelId.equals(evidence.modelId()) || !executionScope.equals(evidence.modelExecutionScope())) {
                throw new IllegalArgumentException("Model evidence identity differs from generation entry");
            }
            return Objects.requireNonNull(evidence.policy(), "attemptEvidence.policy");
        });
    }

    /**
     * Returns the evidence reader after checking its captured identity and policy.
     *
     * @return optional evidence reader for the bound accounting contract
     * @throws IllegalStateException if the reader changed its bound identity or policy
     */
    public Optional<ModelAttemptEvidence> attemptEvidence() {
        attemptEvidence.ifPresent(evidence -> {
            if (!modelId.equals(evidence.modelId()) || !executionScope.equals(evidence.modelExecutionScope())
                    || !attemptPolicy.orElseThrow().equals(evidence.policy())) {
                throw new IllegalStateException("Model evidence changed its bound accounting contract");
            }
        });
        return attemptEvidence;
    }

    /**
     * Accounting contract captured with this executable binding.
     *
     * @return policy captured at composition time, empty when no evidence reader is bound
     */
    public Optional<ModelAttemptPolicy> attemptPolicy() {
        return attemptPolicy;
    }

    /**
     * {@return exact binding provenance}
     */
    public ContributionIdentity provider() {
        return provider;
    }

    /**
     * {@return exact executable adapter}
     */
    public AgentModel model() {
        if (!executionScope.equals(model.executionScope())) {
            throw new IllegalStateException("Model changed its bound execution scope");
        }
        return model;
    }

    /** @return immutable execution scope captured at composition time */
    public Optional<String> executionScope() {
        return executionScope;
    }

    /**
     * {@return model identity captured with this binding}
     */
    public String modelId() {
        return modelId;
    }

    /**
     * {@return capabilities captured with this binding}
     */
    public ModelCapabilities capabilities() {
        return capabilities;
    }

    private static String requireModelId(String value) {
        String exact = Objects.requireNonNull(value, "model.id");
        if (exact.isBlank() || exact.length() > 256) {
            throw new IllegalArgumentException("model.id must be non-blank and at most 256 characters");
        }
        return exact;
    }
}
