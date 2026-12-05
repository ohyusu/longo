package io.github.ohyusu.longo.extension;

import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.util.Optional;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.model.ModelSelectionContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.model.StepModelSelector;
import io.github.ohyusu.longo.harness.tool.ToolExposurePolicy;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Deterministic startup assembly of Host-resolved Harness Extension faces.
 */
public final class HarnessExtensionAssembly {
    private static final int MAX_EXTENSIONS = 1_024;
    private static final int MAX_CONTRIBUTIONS = 16_384;

    private HarnessExtensionAssembly() {
    }

    /**
     * Adds immutable typed capability objects in explicit profile order.
     *
     * <p>The complete input is validated and wrapped before the supplied
     * Harness builder is mutated. The wrapper replaces author-asserted
     * artifact identity with the digest computed by the Host. This operation
     * does not discover code, activate a lifecycle, or transfer ownership of
     * the borrowed capability objects.</p>
     *
     * @param builder explicit Harness builder receiving borrowed capabilities
     * @param extensions resolved native packages in deterministic profile order
     */
    public static void assembleInto(AgentHarness.Builder builder, Collection<ResolvedHarnessExtension> extensions) {
        AgentHarness.Builder target = Objects.requireNonNull(builder, "builder");
        List<ResolvedHarnessExtension> values = List.copyOf(Objects.requireNonNull(extensions, "extensions"));
        if (values.size() > MAX_EXTENSIONS) {
            throw new IllegalArgumentException("extensions must not exceed " + MAX_EXTENSIONS);
        }

        Set<String> extensionIds = new HashSet<>();
        List<ContextContributor> context = new ArrayList<>();
        List<ContextProjector> projectors = new ArrayList<>();
        List<ToolProvider> tools = new ArrayList<>();
        List<ToolExposurePolicy> exposure = new ArrayList<>();
        List<ModelOptionsContributor> modelOptions = new ArrayList<>();
        StepModelSelector modelSelector = null;
        for (ResolvedHarnessExtension value : values) {
            ResolvedHarnessExtension resolved = Objects.requireNonNull(value, "extension");
            String extensionId = resolved.extension().descriptor().id();
            if (!extensionIds.add(extensionId)) {
                throw new IllegalArgumentException("Duplicate Extension id: " + extensionId);
            }
            HarnessExtension extension = resolved.extension();
            ResolvedExtensionArtifact artifact = resolved.artifact();
            for (int index = 0; index < extension.contextContributors().size(); index++) {
                context.add(wrap(artifact, "context", extension.contextContributors().get(index)));
            }
            for (int index = 0; index < extension.contextProjectors().size(); index++) {
                projectors.add(wrap(artifact, "projector", extension.contextProjectors().get(index)));
            }
            for (int index = 0; index < extension.toolProviders().size(); index++) {
                tools.add(wrap(artifact, "tools", extension.toolProviders().get(index)));
            }
            for (int index = 0; index < extension.toolExposurePolicies().size(); index++) {
                exposure.add(wrap(artifact, "tool-exposure", extension.toolExposurePolicies().get(index)));
            }
            for (int index = 0; index < extension.modelOptionsContributors().size(); index++) {
                modelOptions.add(wrap(artifact, "model-options", extension.modelOptionsContributors().get(index)));
            }
            if (extension.modelSelector().isPresent()) {
                if (modelSelector != null) {
                    throw new IllegalArgumentException("Only one Extension StepModelSelector is supported");
                }
                modelSelector = wrap(artifact, "model-selector", extension.modelSelector().orElseThrow());
            }
        }
        int total = Math.addExact(context.size(),
                Math.addExact(projectors.size(),
                        Math.addExact(tools.size(),
                                Math.addExact(exposure.size(),
                                        Math.addExact(modelOptions.size(), modelSelector == null ? 0 : 1)))));
        if (total > MAX_CONTRIBUTIONS) {
            throw new IllegalArgumentException("Extension contributions must not exceed " + MAX_CONTRIBUTIONS);
        }
        // The selector is the only exclusive Builder contribution and the
        // only remaining operation that can collide with pre-existing state.
        // Resolve that collision before applying additive contributions.
        if (modelSelector != null) {
            target.modelSelector(modelSelector);
        }
        context.forEach(target::contextContributor);
        projectors.forEach(target::contextProjector);
        tools.forEach(target::toolProvider);
        exposure.forEach(target::toolExposurePolicy);
        modelOptions.forEach(target::modelOptionsContributor);
    }

    private static ContextContributor wrap(ResolvedExtensionArtifact artifact, String kind, ContextContributor delegate) {
        ContributionIdentity identity = identity(artifact, kind, delegate.identity());
        return new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                return delegate.contribute(step);
            }
        };
    }

    private static ContextProjector wrap(ResolvedExtensionArtifact artifact, String kind, ContextProjector delegate) {
        ContributionIdentity identity = identity(artifact, kind, delegate.identity());
        return new ContextProjector() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext step) {
                return delegate.project(messages, step);
            }
        };
    }

    private static ToolProvider wrap(ResolvedExtensionArtifact artifact, String kind, ToolProvider delegate) {
        ContributionIdentity identity = identity(artifact, kind, delegate.identity());
        return new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext step) {
                return delegate.tools(step);
            }
        };
    }

    private static ToolExposurePolicy wrap(ResolvedExtensionArtifact artifact, String kind, ToolExposurePolicy delegate) {
        ContributionIdentity identity = identity(artifact, kind, delegate.identity());
        return new ToolExposurePolicy() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<Set<String>> exposedToolNames(
                    List<ToolSpec> tools, HarnessStepContext step) {
                return delegate.exposedToolNames(tools, step);
            }
        };
    }

    private static ModelOptionsContributor wrap(ResolvedExtensionArtifact artifact, String kind,
            ModelOptionsContributor delegate) {
        ContributionIdentity identity = identity(artifact, kind, delegate.identity());
        return new ModelOptionsContributor() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<Map<String, Object>> contribute(ResolvedModel model,
                    Map<String, Object> lockedOptions, HarnessStepContext step) {
                return delegate.contribute(model, lockedOptions, step);
            }
        };
    }

    private static StepModelSelector wrap(ResolvedExtensionArtifact artifact, String kind, StepModelSelector delegate) {
        ContributionIdentity identity = identity(artifact, kind, delegate.identity());
        return new StepModelSelector() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<ContributionIdentity> select(ModelSelectionContext context) {
                return delegate.select(context);
            }
        };
    }

    private static ContributionIdentity identity(ResolvedExtensionArtifact artifact, String kind,
            ContributionIdentity declared) {
        ContributionIdentity value = Objects.requireNonNull(declared, "Capability provider returned no identity");
        String id = "extension." + artifact.descriptor().id() + "." + kind + "." + ExactTextDigests.sha256(value.id());
        String revision = revision(artifact.descriptor().version(), value);
        return new ContributionIdentity(id, revision, Optional.of(artifact.artifactDigest()));
    }
    private static String revision(String extensionVersion, ContributionIdentity value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ExactTextDigests.updateFramed(digest, "longo-extension-revision-v1");
            ExactTextDigests.updateFramed(digest, extensionVersion);
            ExactTextDigests.updateFramed(digest, value.id());
            ExactTextDigests.updateFramed(digest, value.revision());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

}
