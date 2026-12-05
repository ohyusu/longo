package io.github.ohyusu.longo.governance.attestation;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.governance.attestation.StepAttestor;
import io.github.ohyusu.longo.governance.attestation.StepAttestationContext;
import io.github.ohyusu.longo.harness.step.HarnessStepAdmissionGate;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.time.Clock;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Commits the exact provider-step identity before model dispatch, outside the
 * Kernel and after the Harness snapshot is frozen.
 */
public final class StepAttestationAdmissionGate implements HarnessStepAdmissionGate {
    private final StepAttestor attestor;
    private final Set<String> grantedCapabilities;
    private final Clock clock;
    private final ContributionIdentity identity;

    /**
     * Creates a bounded gate over one governance attestor.
     *
     * @param attestor semantic attestation implementation
     * @param grantedCapabilities exact capabilities granted to each run
     * @param clock governance observation clock
     * @param identity exact identity of the attestor, grants and gate semantics
     */
    public StepAttestationAdmissionGate(StepAttestor attestor, Set<String> grantedCapabilities, Clock clock,
            ContributionIdentity identity) {
        this.attestor = Objects.requireNonNull(attestor, "attestor");
        this.grantedCapabilities = Set.copyOf(grantedCapabilities);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.identity = Objects.requireNonNull(identity, "identity");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ContributionIdentity identity() {
        return identity;
    }

    @Override
    public CompletionStage<AdmissionDecision> admit(Agent agent, HarnessStepSnapshot snapshot,
            HarnessStepContext context) {
        context.cancellationToken().throwIfCancellationRequested();
        CompletionStage<StepAttestation> attestation;
        try {
            attestation = Objects.requireNonNull(attestor.attestStep(
                            new StepAttestationContext(context.runId(), context.turnId(), agent.id(), agent.version(),
                                    AgentDefinitionDigests.agent(agent), snapshot, context.runLimits(),
                                    grantedCapabilities, clock.instant())), "StepAttestor returned a null step stage");
        } catch (RuntimeException failure) {
            attestation = CompletableFuture.failedFuture(failure);
        }
        return attestation.thenApply(committed -> {
            context.cancellationToken().throwIfCancellationRequested();
            Objects.requireNonNull(committed, "StepAttestor returned no step attestation");
            return AdmissionDecision.accept("harness.step-accepted", "Harness step accepted");
        });
    }
}
