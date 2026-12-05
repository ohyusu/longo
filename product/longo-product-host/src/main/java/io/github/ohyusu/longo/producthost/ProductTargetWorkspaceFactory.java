package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.code.execution.CommandTool;
import io.github.ohyusu.longo.code.execution.TrustedVerifierSpec;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.delivery.ProductTargetVerifier;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/** Rebinds a retained verifier to the target using the Host's current policy and its original mechanism. */
final class ProductTargetWorkspaceFactory implements ProductTargetVerifier.TargetWorkspaceFactory {
    private final ProductHostConfiguration configuration;

    ProductTargetWorkspaceFactory(ProductHostConfiguration configuration) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
    }

    @Override
    public void validate(Path targetWorkspace, Path originalAttemptArtifacts, TrustedVerifierSpec trustedSpec) throws IOException {
        Objects.requireNonNull(trustedSpec, "trustedSpec");
        if (!trustedSpec.mode().equals("argv")
                || trustedSpec.effectiveTimeout().compareTo(configuration.commandTimeout()) > 0)
            throw new IllegalStateException("git.target-verifier-execution-policy-changed");
        Object mechanism = trustedSpec.runnerConfiguration().get("mechanism");
        if (configuration.commandContainer().isPresent()) {
            if (!"OCI_CONTAINER_COMMAND".equals(mechanism))
                throw new IllegalStateException("git.target-verifier-execution-policy-changed");
        } else if (!"HOST_PROCESS".equals(mechanism) && !"LOCAL_OS_SANDBOX".equals(mechanism)) {
            throw new IllegalStateException("git.target-verifier-execution-policy-changed");
        }
        Path target = targetWorkspace.toRealPath();
        Path artifacts = OwnerPrivateStateFiles.prospectiveRealPath(originalAttemptArtifacts);
        Path state = OwnerPrivateStateFiles.prospectiveRealPath(configuration.sessionDirectory());
        if (!artifacts.startsWith(state) || artifacts.equals(state) || artifacts.startsWith(target)
                || target.startsWith(artifacts) || artifacts.startsWith(configuration.workspace()))
            throw new IllegalArgumentException("Target verifier artifacts must stay in the original private Product store");
    }

    @Override public CodeWorkspace open(Path targetWorkspace,Path originalAttemptArtifacts,TrustedVerifierSpec trustedSpec)throws IOException {
        validate(targetWorkspace,originalAttemptArtifacts,trustedSpec);
        Path target=targetWorkspace.toRealPath(),artifacts=OwnerPrivateStateFiles.prospectiveRealPath(originalAttemptArtifacts);
        Object mechanism=trustedSpec.runnerConfiguration().get("mechanism");
        OwnerPrivateStateFiles.privateDirectory(artifacts, "Original target verifier artifacts");
        var builder = CodeWorkspace.builder(target)
                .artifactDirectory(artifacts)
                .maximumCommandDuration(configuration.commandTimeout())
                .verificationGuidance(configuration.experiments().verificationGuidance());
        configuration.commandContainer().ifPresent(container -> builder.isolateCommandsInContainer(container.runtime(),
                container.image(), container.platform(), container.workspacePath(), container.resources()));
        if (configuration.commandContainer().isEmpty() && mechanism.equals("LOCAL_OS_SANDBOX")) builder.isolateCommandsLocally();
        CodeWorkspace workspace = builder.build();
        try {
            CommandTool.requireCompatibleRunner(workspace, trustedSpec);
            return workspace;
        } catch (RuntimeException | Error failure) {
            workspace.close();
            throw failure;
        }
    }
}
