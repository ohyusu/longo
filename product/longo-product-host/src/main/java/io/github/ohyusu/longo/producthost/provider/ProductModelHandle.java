package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Product-owned model plus the Provider resources that must close with its task.
 */
public final class ProductModelHandle implements AutoCloseable {
    private final AgentModel model;
    private final Function<UnaryOperator<AgentModel>, Invocation> assembly;
    private final ProductProviderUsageNormalizer usageNormalizer;
    private final ProductModelCapabilityProfile capabilityProfile;
    private final Optional<ProductModelPricingProfile> pricingProfile;
    private final Runnable closeAction;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ProductModelHandle(AgentModel model, ProductProviderUsageNormalizer usageNormalizer,
            ProductModelCapabilityProfile capabilityProfile, Optional<ProductModelPricingProfile> pricingProfile,
            Runnable closeAction) {
        this(model, physicalAssembly(model), usageNormalizer, capabilityProfile, pricingProfile, closeAction);
    }

    private ProductModelHandle(AgentModel model, Function<UnaryOperator<AgentModel>, Invocation> assembly,
            ProductProviderUsageNormalizer usageNormalizer, ProductModelCapabilityProfile capabilityProfile,
            Optional<ProductModelPricingProfile> pricingProfile, Runnable closeAction) {
        this.model = Objects.requireNonNull(model, "model");
        this.assembly = Objects.requireNonNull(assembly, "assembly");
        this.usageNormalizer = Objects.requireNonNull(usageNormalizer, "usageNormalizer");
        this.capabilityProfile = Objects.requireNonNull(capabilityProfile, "capabilityProfile");
        this.pricingProfile = Objects.requireNonNull(pricingProfile, "pricingProfile");
        this.closeAction = Objects.requireNonNull(closeAction, "closeAction");
    }

    public static ProductModelHandle owned(AgentModel model, Runnable closeAction) {
        return owned(model, ProductProviderUsageNormalizer.totalsOnly(), ProductModelCapabilityProfile.unknown(),
                Optional.empty(), closeAction);
    }

    public static ProductModelHandle owned(AgentModel model, ProductProviderUsageNormalizer usageNormalizer,
            Runnable closeAction) {
        return owned(model, usageNormalizer, ProductModelCapabilityProfile.unknown(), Optional.empty(), closeAction);
    }

    public static ProductModelHandle owned(AgentModel model, ProductModelCapabilityProfile capabilityProfile,
            Runnable closeAction) {
        return owned(model, ProductProviderUsageNormalizer.totalsOnly(), capabilityProfile, Optional.empty(),
                closeAction);
    }

    public static ProductModelHandle owned(AgentModel model, ProductProviderUsageNormalizer usageNormalizer,
            ProductModelCapabilityProfile capabilityProfile, Runnable closeAction) {
        return owned(model, usageNormalizer, capabilityProfile, Optional.empty(), closeAction);
    }

    public static ProductModelHandle owned(AgentModel model, ProductProviderUsageNormalizer usageNormalizer,
            ProductModelCapabilityProfile capabilityProfile, Optional<ProductModelPricingProfile> pricingProfile,
            Runnable closeAction) {
        return new ProductModelHandle(model, usageNormalizer, capabilityProfile, pricingProfile, closeAction);
    }

    public static ProductModelHandle borrowed(AgentModel model) {
        return borrowed(model, ProductModelCapabilityProfile.unknown());
    }

    public static ProductModelHandle borrowed(AgentModel model, ProductModelCapabilityProfile capabilityProfile) {
        return new ProductModelHandle(model, ProductProviderUsageNormalizer.totalsOnly(), capabilityProfile, Optional.empty(), () -> {});
    }

    /**
     * Explicit composition: apply Host instrumentation to the physical Provider,
     * then install accounting and any logical generation/evidence decorators.
     * The callback must retain the declared identity and immutable policy.
     */
    public static ProductModelHandle owned(AgentModel model, Function<UnaryOperator<AgentModel>, Invocation> assembly,
            ProductProviderUsageNormalizer usageNormalizer, ProductModelCapabilityProfile capabilityProfile,
            Optional<ProductModelPricingProfile> pricingProfile, Runnable closeAction) {
        return new ProductModelHandle(model, assembly, usageNormalizer, capabilityProfile, pricingProfile, closeAction);
    }

    public Invocation assemble(UnaryOperator<AgentModel> physicalInstrumentation) {
        AgentModel declared = model();
        Invocation result = Objects.requireNonNull(assembly.apply(Objects.requireNonNull(physicalInstrumentation,
                        "physicalInstrumentation")), "assembled invocation");
        if (!declared.id().equals(result.model().id())
                || !declared.executionScope().equals(result.model().executionScope()) || !declared
            .capabilities()
            .equals(result.model().capabilities())) {
            throw new IllegalArgumentException("Product model assembly changed its declared contract");
        }
        return result;
    }

    /**
     * Exact generation entry and separately authorized committed-evidence reader.
     */
    public record Invocation(AgentModel model, Optional<ModelAttemptEvidence> attemptEvidence) {
        public Invocation {
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(attemptEvidence, "attemptEvidence");
            attemptEvidence.ifPresent(evidence -> {
                Objects.requireNonNull(evidence.policy(), "attemptEvidence.policy");
                if (!model.id().equals(evidence.modelId())
                        || !model.executionScope().equals(evidence.modelExecutionScope())) {
                    throw new IllegalArgumentException("Product model evidence identity differs from generation entry");
                }
            });
        }
    }

    private static Function<UnaryOperator<AgentModel>, Invocation> physicalAssembly(AgentModel model) {
        if (model instanceof ModelAttemptEvidence) {
            throw new IllegalArgumentException("Accounted models require explicit physical Provider assembly");
        }
        return instrumentation -> new Invocation(instrumentation.apply(model), Optional.empty());
    }
    public AgentModel model() {
        if (closed.get()) {
            throw new IllegalStateException("Product model is already closed");
        }
        return model;
    }

    public ProductProviderUsageNormalizer usageNormalizer() {
        if (closed.get()) {
            throw new IllegalStateException("Product model is already closed");
        }
        return usageNormalizer;
    }

    public ProductModelCapabilityProfile capabilityProfile() {
        if (closed.get()) {
            throw new IllegalStateException("Product model is already closed");
        }
        return capabilityProfile;
    }

    public Optional<ProductModelPricingProfile> pricingProfile() {
        if (closed.get()) {
            throw new IllegalStateException("Product model is already closed");
        }
        return pricingProfile;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            closeAction.run();
        }
    }
}
