package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentRunHandle;
import com.alibaba.compileflow.agent.core.AgentRunners;
import com.alibaba.compileflow.agent.core.LocalAgentRunnerOptions;
import com.alibaba.compileflow.agent.api.runtime.AgentRunner;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** Fail-closed local runner that binds execution to an ApplicationManifest. */
public final class GovernedAgentRunner implements AgentRunner {

    private final ApplicationManifest manifest;
    private final GovernanceSnapshotRecorder snapshotRecorder;
    private final FileRuntimeAttestor persistentAttestor;
    private final AgentRunner delegate;

    public GovernedAgentRunner(
            ApplicationManifest manifest,
            LocalAgentRunnerOptions baseOptions) {
        this(
                manifest,
                baseOptions,
                newSnapshotRecorder(manifest, baseOptions),
                null);
    }

    /**
     * Creates a governed runner whose run/turn snapshot attestations are
     * synchronously appended to a bounded, hash-chained audit file.
     */
    public static GovernedAgentRunner persistent(
            ApplicationManifest manifest,
            LocalAgentRunnerOptions baseOptions,
            Path auditFile) throws IOException {
        GovernanceSnapshotRecorder recorder = newSnapshotRecorder(
                manifest, baseOptions);
        FileRuntimeAttestor persistent = new FileRuntimeAttestor(
                auditFile, recorder);
        try {
            return new GovernedAgentRunner(
                    manifest, baseOptions, recorder, persistent);
        } catch (RuntimeException | Error failure) {
            try {
                persistent.close();
            } catch (RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private GovernedAgentRunner(
            ApplicationManifest manifest,
            LocalAgentRunnerOptions baseOptions,
            GovernanceSnapshotRecorder snapshotRecorder,
            FileRuntimeAttestor persistentAttestor) {
        this.manifest = Objects.requireNonNull(manifest, "manifest");
        this.snapshotRecorder = Objects.requireNonNull(
                snapshotRecorder, "snapshotRecorder");
        this.persistentAttestor = persistentAttestor;
        LocalAgentRunnerOptions.Builder governed = baseOptions.toBuilder()
                .toolPolicy(new ManifestToolPolicy(
                        manifest, baseOptions.toolPolicy()))
                .runtimeAttestor(persistentAttestor == null
                        ? snapshotRecorder
                        : persistentAttestor);
        this.delegate = AgentRunners.local(governed.build());
    }

    @Override
    public AgentRunHandle start(
            Agent agent, AgentRequest request) {
        ManifestVerification verification = ManifestVerifier.verify(
                manifest, agent);
        if (!verification.valid()) {
            throw new ManifestViolationException(verification);
        }
        return delegate.start(agent, request);
    }

    @Override
    public void close() {
        RuntimeException failure = null;
        try {
            delegate.close();
        } catch (RuntimeException closeFailure) {
            failure = closeFailure;
        }
        if (persistentAttestor != null) {
            try {
                persistentAttestor.close();
            } catch (RuntimeException closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    public GovernanceSnapshotRecorder snapshotRecorder() {
        return snapshotRecorder;
    }

    private static GovernanceSnapshotRecorder newSnapshotRecorder(
            ApplicationManifest manifest,
            LocalAgentRunnerOptions baseOptions) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(baseOptions, "baseOptions");
        if (baseOptions.runtimeAttestor().isPresent()) {
            throw new IllegalArgumentException(
                    "GovernedAgentRunner owns the RuntimeAttestor boundary");
        }
        verifyConfiguredExtensions(
                manifest,
                baseOptions.contextSources(),
                ManifestComponentKind.CONTEXT_SOURCE);
        verifyConfiguredExtensions(
                manifest,
                baseOptions.contextTransformers(),
                ManifestComponentKind.CONTEXT_TRANSFORMER);
        verifyConfiguredExtensions(
                manifest,
                baseOptions.inputGuardrails(),
                ManifestComponentKind.INPUT_GUARDRAIL);
        verifyConfiguredExtensions(
                manifest,
                baseOptions.outputGuardrails(),
                ManifestComponentKind.OUTPUT_GUARDRAIL);
        return new GovernanceSnapshotRecorder(
                manifest,
                baseOptions.contextSources(),
                baseOptions.contextTransformers(),
                baseOptions.inputGuardrails(),
                baseOptions.outputGuardrails());
    }

    private static void verifyConfiguredExtensions(
            ApplicationManifest manifest,
            Collection<? extends RuntimeExtension> extensions,
            ManifestComponentKind kind) {
        List<ManifestProblem> problems = new ArrayList<>();
        for (RuntimeExtension extension : extensions) {
            if (extension.artifactDigest().isEmpty()) {
                problems.add(new ManifestProblem(
                        "manifest.extension-digest-missing",
                        "Governed extension has no artifact digest: "
                                + kind + ":" + extension.id()));
                continue;
            }
            ManifestComponent admitted = manifest.findComponent(
                    kind, extension.id(), extension.version()).orElse(null);
            if (admitted == null) {
                problems.add(new ManifestProblem(
                        "manifest.extension-not-admitted",
                        "Extension is not admitted: " + kind + ":"
                                + extension.id() + "@" + extension.version()));
                continue;
            }
            try {
                ManifestComponent actual = ManifestComponent.from(
                        extension, kind);
                if (!actual.contractDigest().equals(
                        admitted.contractDigest())) {
                    problems.add(new ManifestProblem(
                            "manifest.extension-mismatch",
                            "Extension provenance or artifact differs: "
                                    + kind + ":" + extension.id()));
                }
            } catch (IllegalArgumentException invalid) {
                problems.add(new ManifestProblem(
                        "manifest.extension-invalid",
                        "Extension metadata is invalid: " + kind + ":"
                                + extension.id() + ": "
                                + invalid.getMessage()));
            }
        }
        if (!problems.isEmpty()) {
            throw new ManifestViolationException(
                    new ManifestVerification(problems));
        }
    }
}
