package io.github.ohyusu.longo.extension;

import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.model.StepModelSelector;
import io.github.ohyusu.longo.harness.tool.ToolExposurePolicy;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Immutable trusted-native Harness face of one Extension package.
 *
 * <p>This 0.1 value has no lifecycle callbacks, lookup, event bus, service
 * registry, or dynamic loading semantics. Capability objects supplied to its
 * builder are borrowed: the owner that constructed them remains responsible
 * for their lifecycle. This borrowed bundle does not preclude a separately
 * proven composition-owned acquisition contract in a later API. It is also
 * not a source compiler, candidate evaluator, or hot-replacement mechanism.</p>
 */
public final class HarnessExtension {
    private static final int MAX_CONTRIBUTIONS = 4_096;
    private final ExtensionDescriptor descriptor;
    private final List<ContextContributor> contextContributors;
    private final List<ContextProjector> contextProjectors;
    private final List<ToolProvider> toolProviders;
    private final List<ToolExposurePolicy> toolExposurePolicies;
    private final List<ModelOptionsContributor> modelOptionsContributors;
    private final Optional<StepModelSelector> modelSelector;

    private HarnessExtension(Builder builder) {
        this.descriptor = builder.descriptor;
        this.contextContributors = validated(builder.contextContributors, ContextContributor::identity,
                "ContextContributor");
        this.contextProjectors = validated(builder.contextProjectors, ContextProjector::identity, "ContextProjector");
        this.toolProviders = validated(builder.toolProviders, ToolProvider::identity, "ToolProvider");
        this.toolExposurePolicies = validated(builder.toolExposurePolicies, ToolExposurePolicy::identity,
                "ToolExposurePolicy");
        this.modelOptionsContributors = validated(builder.modelOptionsContributors, ModelOptionsContributor::identity,
                "ModelOptionsContributor");
        this.modelSelector = Optional.ofNullable(builder.modelSelector);
        this.modelSelector.ifPresent(selector -> Objects.requireNonNull(selector.identity(),
                "StepModelSelector returned no identity"));
        int total = Math.addExact(contextContributors.size(),
                Math.addExact(contextProjectors.size(),
                        Math.addExact(toolProviders.size(),
                                Math.addExact(toolExposurePolicies.size(),
                                        Math.addExact(modelOptionsContributors.size(), modelSelector.isPresent() ? 1 : 0)))));
        if (total > MAX_CONTRIBUTIONS) {
            throw new IllegalArgumentException("Harness Extension contributions must not exceed " + MAX_CONTRIBUTIONS);
        }
    }

    /**
     * @param descriptor author-declared logical Extension identity
     * @return builder for one immutable native package
     */
    public static Builder builder(ExtensionDescriptor descriptor) {
        return new Builder(descriptor);
    }

    /**
     * @return logical author-declared Extension identity
     */
    public ExtensionDescriptor descriptor() {
        return descriptor;
    }

    /**
     * @return ordered Context contributors
     */
    public List<ContextContributor> contextContributors() {
        return contextContributors;
    }

    /**
     * @return ordered Context projectors
     */
    public List<ContextProjector> contextProjectors() {
        return contextProjectors;
    }

    /**
     * @return ordered Tool providers
     */
    public List<ToolProvider> toolProviders() {
        return toolProviders;
    }

    /**
     * @return monotonic Tool presentation policies
     */
    public List<ToolExposurePolicy> toolExposurePolicies() {
        return toolExposurePolicies;
    }

    /**
     * @return additive Model option contributors
     */
    public List<ModelOptionsContributor> modelOptionsContributors() {
        return modelOptionsContributors;
    }

    /**
     * @return exclusive Model selector contributed by this face, if any
     */
    public Optional<StepModelSelector> modelSelector() {
        return modelSelector;
    }

    private static <T> List<T> validated(List<T> values, Function<T, ContributionIdentity> identity, String kind) {
        List<T> copy = List.copyOf(values);
        Set<String> identities = new HashSet<>();
        for (T provider : copy) {
            T exact = Objects.requireNonNull(provider, kind);
            ContributionIdentity key = Objects.requireNonNull(identity.apply(exact), kind + " returned no identity");
            if (!identities.add(key.id())) {
                throw new IllegalArgumentException("Duplicate " + kind + " id: " + key.id());
            }
        }
        return copy;
    }

    /**
     * Explicit authoring builder with only typed contribution methods.
     */
    public static final class Builder {
        private final ExtensionDescriptor descriptor;
        private final List<ContextContributor> contextContributors = new ArrayList<>();
        private final List<ContextProjector> contextProjectors = new ArrayList<>();
        private final List<ToolProvider> toolProviders = new ArrayList<>();
        private final List<ToolExposurePolicy> toolExposurePolicies = new ArrayList<>();
        private final List<ModelOptionsContributor> modelOptionsContributors = new ArrayList<>();
        private StepModelSelector modelSelector;

        private Builder(ExtensionDescriptor descriptor) {
            this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        }

        /**
         * @param value typed Context contributor
         * @return this builder
         */
        public Builder contextContributor(ContextContributor value) {
            contextContributors.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * @param value typed Context projector
         * @return this builder
         */
        public Builder contextProjector(ContextProjector value) {
            contextProjectors.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * @param value typed exact Tool provider
         * @return this builder
         */
        public Builder toolProvider(ToolProvider value) {
            toolProviders.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * @param value typed monotonic Tool presentation policy
         * @return this builder
         */
        public Builder toolExposurePolicy(ToolExposurePolicy value) {
            toolExposurePolicies.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * @param value typed additive Model option contributor
         * @return this builder
         */
        public Builder modelOptionsContributor(ModelOptionsContributor value) {
            modelOptionsContributors.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * @param value exclusive Model selector
         * @return this builder
         */
        public Builder modelSelector(StepModelSelector value) {
            if (modelSelector != null) {
                throw new IllegalStateException("Only one StepModelSelector is supported per face");
            }
            modelSelector = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * @return one immutable trusted-native Harness face
         */
        public HarnessExtension build() {
            return new HarnessExtension(this);
        }
    }
}
