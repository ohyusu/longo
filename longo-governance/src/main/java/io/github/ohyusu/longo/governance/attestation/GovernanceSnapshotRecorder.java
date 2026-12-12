package io.github.ohyusu.longo.governance.attestation;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.governance.attestation.StepAttestation;
import io.github.ohyusu.longo.governance.attestation.StepAttestor;
import io.github.ohyusu.longo.governance.attestation.StepAttestationContext;
import io.github.ohyusu.longo.governance.manifest.ApplicationManifest;
import io.github.ohyusu.longo.governance.manifest.CanonicalDigests;
import io.github.ohyusu.longo.governance.manifest.ManifestAgent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Governance-owned bounded authority for exact step attestations.
 */
public final class GovernanceSnapshotRecorder implements StepAttestor {
    private static final int DEFAULT_MAX_RUNS = 10_000;
    private static final int DEFAULT_MAX_STEPS = 100_000;
    private final ApplicationManifest manifest;
    private final int maxRuns;
    private final int maxSteps;
    private final Map<RunId, String> runIdentities = new HashMap<>();
    private final Map<StepKey, StepAttestation> steps = new HashMap<>();

    /**
     * Creates an in-memory recorder with conservative default capacities.
     *
     * @param manifest admitted application contracts
     */
    public GovernanceSnapshotRecorder(ApplicationManifest manifest) {
        this(manifest, DEFAULT_MAX_RUNS, DEFAULT_MAX_STEPS);
    }

    /**
     * Creates an in-memory recorder with explicit hard capacities.
     *
     * @param manifest admitted application contracts
     * @param maxRuns maximum distinct run identities retained
     * @param maxSteps maximum distinct step attestations retained
     */
    public GovernanceSnapshotRecorder(ApplicationManifest manifest, int maxRuns, int maxSteps) {
        this.manifest = Objects.requireNonNull(manifest, "manifest");
        if (maxRuns < 1 || maxSteps < 1) {
            throw new IllegalArgumentException("Attestation capacities must be positive");
        }
        this.maxRuns = maxRuns;
        this.maxSteps = maxSteps;
    }

    @Override
    public synchronized CompletionStage<StepAttestation> attestStep(StepAttestationContext context) {
        PreparedStep prepared;
        try {
            prepared = prepareStep(context);
        } catch (IllegalStateException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        commitStep(prepared);
        return CompletableFuture.completedFuture(prepared.attestation());
    }

    synchronized PreparedStep prepareStep(StepAttestationContext context) {
        Objects.requireNonNull(context, "context");
        ManifestAgent admitted = manifest
            .findAgent(context.agentId(), context.agentVersion())
            .orElseThrow(() -> new IllegalStateException("Agent is not admitted by the application manifest"));
        if (!admitted.contractDigest().equals(context.agentContractDigest())) {
            throw new IllegalStateException("Agent contract differs from the admitted manifest");
        }

        String runIdentity = runIdentity(context);
        String previousRun = runIdentities.get(context.runId());
        if (previousRun != null && !previousRun.equals(runIdentity)) {
            throw new IllegalStateException("Run ID was attested with different semantic input");
        }
        boolean newRun = previousRun == null;
        if (newRun && runIdentities.size() >= maxRuns) {
            throw new IllegalStateException("Run attestation capacity was exhausted");
        }

        String digest = CanonicalDigests.fields(Map.of("runIdentity", runIdentity, "turnId", context.turnId().value(),
                "harnessStepDigest", context.harnessStep().digest()));
        StepAttestation attestation = new StepAttestation("compileflow.step-attestation.v1", digest,
                Map.of("manifestDigest", manifest.digest(), "agentContractDigest", context.agentContractDigest(),
                        "harnessStepDigest", context.harnessStep().digest(), "runtimeGeneration",
                        Long.toString(context.harnessStep().runtime().generation())));
        StepKey stepKey = new StepKey(context.runId(), context.turnId());
        StepAttestation previous = steps.get(stepKey);
        if (previous != null && !previous.digest().equals(digest)) {
            throw new IllegalStateException("Turn ID was attested with different semantic input");
        }
        boolean newStep = previous == null;
        if (newStep && steps.size() >= maxSteps) {
            throw new IllegalStateException("Step attestation capacity was exhausted");
        }
        return new PreparedStep(context.runId(), context.turnId(), runIdentity, attestation, newRun, newStep);
    }

    synchronized void commitStep(PreparedStep prepared) {
        if (prepared.newRun()) {
            runIdentities.put(prepared.runId(), prepared.runIdentity());
        }
        if (prepared.newStep()) {
            steps.put(new StepKey(prepared.runId(), prepared.turnId()), prepared.attestation());
        }
    }

    /**
     * Looks up an already committed step attestation.
     *
     * @param runId exact run identity
     * @param turnId exact provider-turn identity
     * @return matching attestation when previously committed
     */
    public synchronized Optional<StepAttestation> stepAttestation(RunId runId, TurnId turnId) {
        return Optional.ofNullable(steps.get(new StepKey(runId, turnId)));
    }

    GovernanceSnapshotRecorder recoveryBuffer() {
        return new GovernanceSnapshotRecorder(manifest, maxRuns, maxSteps);
    }

    synchronized void mergeVerified(GovernanceSnapshotRecorder verified) {
        // Recheck the current shared state under the same lock as live attestations.
        var merged = recoveryBuffer();
        merged.runIdentities.putAll(runIdentities);
        merged.steps.putAll(steps);
        verified.steps.forEach((key, value) -> merged.restoreStep(key.runId(), key.turnId(),
                verified.runIdentities.get(key.runId()), value));
        runIdentities.putAll(verified.runIdentities);
        steps.putAll(verified.steps);
    }

    void restoreStep(RunId runId, TurnId turnId, String runIdentity, StepAttestation restored) {
        RunId exactRun = Objects.requireNonNull(runId, "runId");
        TurnId exactTurn = Objects.requireNonNull(turnId, "turnId");
        CanonicalDigests.requireSha256(runIdentity, "runIdentity");
        String digest = CanonicalDigests.fields(Map.of("runIdentity", runIdentity, "turnId", turnId.value(),
                "harnessStepDigest", restored.metadata().get("harnessStepDigest")));
        if (!digest.equals(restored.digest()) || !"compileflow.step-attestation.v1".equals(restored.kind())) {
            throw new IllegalStateException("Persisted Step attestation does not match its evidence");
        }
        String previousRun = runIdentities.get(exactRun);
        if (previousRun != null && !previousRun.equals(runIdentity)) {
            throw new IllegalStateException("Persisted Run ID has conflicting semantic identities");
        }
        StepKey stepKey = new StepKey(exactRun, exactTurn);
        StepAttestation previousStep = steps.get(stepKey);
        if (previousStep != null && !previousStep.equals(restored)) {
            throw new IllegalStateException("Persisted Step identity has conflicting attestations");
        }
        if (previousRun == null && runIdentities.size() >= maxRuns) {
            throw new IllegalStateException("Persisted Run attestation capacity was exhausted");
        }
        if (previousStep == null && steps.size() >= maxSteps) {
            throw new IllegalStateException("Persisted Step attestation capacity was exhausted");
        }
        runIdentities.putIfAbsent(exactRun, runIdentity);
        steps.putIfAbsent(stepKey, restored);
    }

    private String runIdentity(StepAttestationContext context) {
        List<String> grants = new ArrayList<>(context.grantedCapabilities());
        grants.sort(String::compareTo);
        return CanonicalDigests.fields(Map.of("runId", context.runId().value(), "manifestDigest", manifest.digest(),
                "agentId", context.agentId().value(), "agentVersion", context.agentVersion(), "agentContractDigest",
                context.agentContractDigest(), "grants", grants, "limits", limits(context.limits())));
    }

    private static Map<String, Object> limits(RunLimits limits) {
        return Map.ofEntries(Map.entry("maxProviderTurns", limits.maxProviderTurns()),
                Map.entry("maxToolCalls", limits.maxToolCalls()), Map.entry("maxInputTokens", limits.maxInputTokens()),
                Map.entry("maxOutputTokens", limits.maxOutputTokens()),
                Map.entry("maxOutputCharacters", limits.maxOutputCharacters()),
                Map.entry("maxDuration", limits.maxDuration().toString()),
                Map.entry("maxCost", limits.maxCost().toPlainString()),
                Map.entry("maxInputMessages", limits.maxInputMessages()),
                Map.entry("maxInputCharacters", limits.maxInputCharacters()),
                Map.entry("usageEvidencePolicy", limits.usageEvidencePolicy().name()));
    }

    record PreparedStep(RunId runId, TurnId turnId, String runIdentity, StepAttestation attestation, boolean newRun,
            boolean newStep) {}

    private record StepKey(RunId runId, TurnId turnId) {
        private StepKey {
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(turnId, "turnId");
        }
    }
}
