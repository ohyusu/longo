package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.HarnessStepAdmissionGate;
import io.github.ohyusu.longo.harness.step.ContributionRegistration;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import io.github.ohyusu.longo.harness.tool.ToolExposurePolicy;
import io.github.ohyusu.longo.harness.model.StepModelSelector;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Immutable identity of one Host-created Harness runtime generation.
 *
 * <p>The generation is assigned by the Host and changes only when a new JVM
 * runtime/deployment is assembled. The capability digest covers the
 * domain-canonical typed providers and policies available to that runtime.
 * Dynamic provider and policy results are
 * captured separately by {@link HarnessStepSnapshot#digest()} at each step
 * boundary. The generation is a Host publication locator, not by itself a
 * complete Product release identity or promotion record.</p>
 *
 * @param generation positive Host runtime generation
 * @param capabilityDigest canonical native capability SHA-256
 */
public record HarnessRuntimeIdentity(long generation, String capabilityDigest) {
    /**
     * Validates a positive generation and SHA-256 composition digest.
     *
     * @param generation positive Host runtime generation
     * @param capabilityDigest canonical native capability SHA-256
     */
    public HarnessRuntimeIdentity {
        if (generation < 1L) {
            throw new IllegalArgumentException("generation must be positive");
        }
        capabilityDigest = Objects.requireNonNull(capabilityDigest, "capabilityDigest");
        if (!capabilityDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("capabilityDigest must be a lowercase SHA-256 value");
        }
    }

    static HarnessRuntimeIdentity create(long generation,
            List<ContributionRegistration<ContextContributor>> contextContributors,
            List<ContributionRegistration<ContextProjector>> contextProjectors,
            List<ContributionRegistration<ToolProvider>> toolProviders,
            List<ContributionRegistration<ToolExposurePolicy>> toolExposurePolicies, List<ResolvedModel> modelCandidates,
            ContributionRegistration<StepModelSelector> modelSelector,
            List<ContributionRegistration<ModelOptionsContributor>> modelOptionsContributors,
            HarnessStepAdmissionGate stepAdmissionGate) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        add(digest, "compileflow-harness-runtime-v1");
        for (ContributionRegistration<ContextContributor> contributor : contextContributors) {
            provider(digest, "context", contributor);
        }
        for (ContributionRegistration<ContextProjector> projector : contextProjectors) {
            provider(digest, "projector", projector);
        }
        for (ContributionRegistration<ToolProvider> provider : toolProviders) {
            provider(digest, "tools", provider);
        }
        for (ContributionRegistration<ToolExposurePolicy> policy : toolExposurePolicies) {
            provider(digest, "tool-exposure", policy);
        }
        for (ResolvedModel candidate : modelCandidates) {
            add(digest, "model-candidate");
            identity(digest, candidate.provider());
            add(digest, candidate.modelId());
            add(digest, Boolean.toString(candidate.capabilities().toolCalling()));
            add(digest, Boolean.toString(candidate.capabilities().structuredOutput()));
        }
        if (modelSelector != null) {
            provider(digest, "model-selector", modelSelector);
        }
        for (ContributionRegistration<ModelOptionsContributor> contributor : modelOptionsContributors) {
            provider(digest, "model-options", contributor);
        }
        if (stepAdmissionGate != null) {
            add(digest, "step-admission");
            identity(digest,
                    Objects.requireNonNull(stepAdmissionGate.identity(), "HarnessStepAdmissionGate returned no identity"));
        }
        return new HarnessRuntimeIdentity(generation, HexFormat.of().formatHex(digest.digest()));
    }

    private static void provider(MessageDigest digest, String kind, ContributionRegistration<?> registration) {
        ContributionRegistration<?> exact = Objects.requireNonNull(registration, "registration");
        ContributionIdentity value = exact.identity();
        add(digest, kind);
        identity(digest, value);
        add(digest, exact.requirement().name());
    }

    private static void identity(MessageDigest digest, ContributionIdentity value) {
        add(digest, value.id());
        add(digest, value.revision());
        add(digest, value.artifactDigest().orElse(""));
    }

    private static void add(MessageDigest digest, String value) {
        ExactTextDigests.updateFramed(digest, value);
    }
}
