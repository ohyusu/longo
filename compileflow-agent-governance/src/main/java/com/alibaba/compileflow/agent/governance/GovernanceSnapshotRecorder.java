package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.attestation.RunAttestationContext;
import com.alibaba.compileflow.agent.api.attestation.RuntimeAttestation;
import com.alibaba.compileflow.agent.api.attestation.RuntimeAttestor;
import com.alibaba.compileflow.agent.api.attestation.TurnAttestationContext;
import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Captures exact governed RunSnapshot and TurnSnapshot facts in memory. */
public final class GovernanceSnapshotRecorder implements RuntimeAttestor {

    private static final int DEFAULT_MAX_RUN_SNAPSHOTS = 10_000;
    private static final int DEFAULT_MAX_TURN_SNAPSHOTS = 100_000;

    private final ApplicationManifest manifest;
    private final List<String> enabledComponentDigests;
    private final int maxRunSnapshots;
    private final int maxTurnSnapshots;
    private final Map<RunId, RunSnapshot> runs = new HashMap<>();
    private final Map<TurnId, TurnSnapshot> turns = new HashMap<>();

    public GovernanceSnapshotRecorder(
            ApplicationManifest manifest,
            Collection<? extends RuntimeExtension> contextSources,
            Collection<? extends RuntimeExtension> contextTransformers) {
        this(
                manifest,
                contextSources,
                contextTransformers,
                List.of(),
                List.of(),
                DEFAULT_MAX_RUN_SNAPSHOTS,
                DEFAULT_MAX_TURN_SNAPSHOTS);
    }

    public GovernanceSnapshotRecorder(
            ApplicationManifest manifest,
            Collection<? extends RuntimeExtension> contextSources,
            Collection<? extends RuntimeExtension> contextTransformers,
            Collection<? extends RuntimeExtension> inputGuardrails,
            Collection<? extends RuntimeExtension> outputGuardrails) {
        this(
                manifest,
                contextSources,
                contextTransformers,
                inputGuardrails,
                outputGuardrails,
                DEFAULT_MAX_RUN_SNAPSHOTS,
                DEFAULT_MAX_TURN_SNAPSHOTS);
    }

    public GovernanceSnapshotRecorder(
            ApplicationManifest manifest,
            Collection<? extends RuntimeExtension> contextSources,
            Collection<? extends RuntimeExtension> contextTransformers,
            Collection<? extends RuntimeExtension> inputGuardrails,
            Collection<? extends RuntimeExtension> outputGuardrails,
            int maxRunSnapshots,
            int maxTurnSnapshots) {
        this.manifest = Objects.requireNonNull(manifest, "manifest");
        if (maxRunSnapshots < 1 || maxTurnSnapshots < 1) {
            throw new IllegalArgumentException(
                    "Snapshot capacities must be positive");
        }
        this.maxRunSnapshots = maxRunSnapshots;
        this.maxTurnSnapshots = maxTurnSnapshots;
        List<String> components = new ArrayList<>();
        contextSources.forEach(extension -> components.add(
                ManifestComponent.from(
                        extension,
                        ManifestComponentKind.CONTEXT_SOURCE)
                        .contractDigest()));
        contextTransformers.forEach(extension -> components.add(
                ManifestComponent.from(
                        extension,
                        ManifestComponentKind.CONTEXT_TRANSFORMER)
                        .contractDigest()));
        inputGuardrails.forEach(extension -> components.add(
                ManifestComponent.from(
                        extension,
                        ManifestComponentKind.INPUT_GUARDRAIL)
                        .contractDigest()));
        outputGuardrails.forEach(extension -> components.add(
                ManifestComponent.from(
                        extension,
                        ManifestComponentKind.OUTPUT_GUARDRAIL)
                        .contractDigest()));
        components.sort(String::compareTo);
        this.enabledComponentDigests = List.copyOf(components);
    }

    @Override
    public synchronized CompletionStage<RuntimeAttestation> attestRun(
            RunAttestationContext context) {
        PreparedRun prepared;
        try {
            prepared = prepareRun(context);
        } catch (IllegalStateException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        commitRun(prepared);
        return CompletableFuture.completedFuture(prepared.attestation());
    }

    synchronized PreparedRun prepareRun(RunAttestationContext context) {
        RunSnapshot snapshot = RunSnapshot.capture(
                context.runId(),
                manifest,
                context.agent(),
                context.grantedCapabilities(),
                enabledComponentDigests,
                context.createdAt());
        RunSnapshot previous = runs.get(context.runId());
        if (previous != null && !previous.digest().equals(snapshot.digest())) {
            throw new IllegalStateException(
                    "Run ID was attested with different semantic input");
        }
        boolean newSnapshot = previous == null;
        if (newSnapshot && runs.size() >= maxRunSnapshots) {
            throw new IllegalStateException(
                    "Run snapshot capacity was exhausted");
        }
        RuntimeAttestation attestation = new RuntimeAttestation(
                "compileflow.run-snapshot.v1",
                snapshot.digest(),
                Map.of(
                        "manifestDigest", manifest.digest(),
                        "agentContractDigest", snapshot.agentContractDigest(),
                        "enabledComponents", Integer.toString(
                                enabledComponentDigests.size())));
        return new PreparedRun(
                context.runId(), snapshot, attestation, newSnapshot);
    }

    synchronized void commitRun(PreparedRun prepared) {
        if (prepared.newSnapshot()) {
            runs.put(prepared.id(), prepared.snapshot());
        }
    }

    @Override
    public synchronized CompletionStage<RuntimeAttestation> attestTurn(
            TurnAttestationContext context) {
        PreparedTurn prepared;
        try {
            prepared = prepareTurn(context);
        } catch (IllegalStateException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        commitTurn(prepared);
        return CompletableFuture.completedFuture(prepared.attestation());
    }

    synchronized PreparedTurn prepareTurn(TurnAttestationContext context) {
        RunSnapshot run = runs.get(context.runId());
        if (run == null) {
            throw new IllegalStateException(
                    "Turn cannot be attested before its run");
        }
        if (context.runAttestationDigest().isEmpty()
                || !run.digest().equals(
                context.runAttestationDigest().orElseThrow())) {
            throw new IllegalStateException(
                    "Turn references a different run attestation");
        }
        TurnSnapshot snapshot = TurnSnapshot.capture(
                context.turnId(),
                run,
                context.agent().modelId(),
                context.modelRequest(),
                context.contextComponents(),
                context.createdAt());
        TurnSnapshot previous = turns.get(context.turnId());
        if (previous != null && !previous.digest().equals(snapshot.digest())) {
            throw new IllegalStateException(
                    "Turn ID was attested with different semantic input");
        }
        boolean newSnapshot = previous == null;
        if (newSnapshot && turns.size() >= maxTurnSnapshots) {
            throw new IllegalStateException(
                    "Turn snapshot capacity was exhausted");
        }
        RuntimeAttestation attestation = new RuntimeAttestation(
                "compileflow.turn-snapshot.v1",
                snapshot.digest(),
                Map.of(
                        "runSnapshotDigest", run.digest(),
                        "messagesDigest", snapshot.messagesDigest(),
                        "visibleTools", Integer.toString(
                                snapshot.visibleToolDigests().size())));
        return new PreparedTurn(
                context.turnId(), snapshot, attestation, newSnapshot);
    }

    synchronized void commitTurn(PreparedTurn prepared) {
        if (prepared.newSnapshot()) {
            turns.put(prepared.id(), prepared.snapshot());
        }
    }

    public synchronized Optional<RunSnapshot> runSnapshot(RunId runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    public synchronized Optional<TurnSnapshot> turnSnapshot(TurnId turnId) {
        return Optional.ofNullable(turns.get(turnId));
    }

    record PreparedRun(
            RunId id,
            RunSnapshot snapshot,
            RuntimeAttestation attestation,
            boolean newSnapshot) {
    }

    record PreparedTurn(
            TurnId id,
            TurnSnapshot snapshot,
            RuntimeAttestation attestation,
            boolean newSnapshot) {
    }
}
