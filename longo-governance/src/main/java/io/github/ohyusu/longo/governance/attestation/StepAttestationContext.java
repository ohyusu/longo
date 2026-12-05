package io.github.ohyusu.longo.governance.attestation;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * Exact admitted Agent and Harness identities for one provider step.
 */
public record StepAttestationContext(RunId runId, TurnId turnId, AgentId agentId, String agentVersion,
        String agentContractDigest, HarnessStepSnapshot harnessStep, RunLimits limits, Set<String> grantedCapabilities,
        Instant createdAt) {
    /**
     * Validates one exact provider-step attestation context.
     *
     * @param runId owning Run identity
     * @param turnId exact provider Turn identity
     * @param agentId Agent identity
     * @param agentVersion Agent semantic version
     * @param agentContractDigest canonical Agent contract digest
     * @param harnessStep exact immutable Harness step
     * @param limits admitted mechanical limits
     * @param grantedCapabilities immutable authority grants
     * @param createdAt context creation time
     */
    public StepAttestationContext {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        agentId = Objects.requireNonNull(agentId, "agentId");
        agentVersion = ApiValues.requireText(agentVersion, "agentVersion", 128);
        if (agentContractDigest == null || !agentContractDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("agentContractDigest must be lowercase SHA-256");
        }
        harnessStep = Objects.requireNonNull(harnessStep, "harnessStep");
        limits = Objects.requireNonNull(limits, "limits");
        grantedCapabilities = Set.copyOf(grantedCapabilities);
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }
}
