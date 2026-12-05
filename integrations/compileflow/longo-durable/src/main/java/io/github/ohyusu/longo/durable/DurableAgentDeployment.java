package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.material.ExecutionRegistration;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessRuntimeIdentity;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact static implementation universe resolved by the Durable Agent Process.
 *
 * <p>This is an adapter deployment value, not a third Harness truth layer.
 * The Harness still owns per-Step composition. The deployment only pins the
 * historical Model/Tool implementations and recovery policies that a Run may
 * resolve.</p>
 */
public final class DurableAgentDeployment {
    private static final int MAX_MODELS = 256;
    private static final int MAX_TOOLS = 4_096;
    private static final Comparator<ContributionIdentity> PROVIDER_ORDER = Comparator
        .comparing(ContributionIdentity::id)
        .thenComparing(ContributionIdentity::revision)
        .thenComparing(identity -> identity.artifactDigest().orElse(""));
    private final Agent agent;
    private final AgentHarness harness;
    private final HarnessRuntimeIdentity runtime;
    private final String nativeArtifactDigest;
    private final List<DurableModelBinding> models;
    private final List<DurableToolBinding> tools;
    private final Map<ContributionIdentity, DurableModelBinding> modelsByProvider;
    private final Map<ToolKey, DurableToolBinding> toolsByBinding;
    private final OfflineJsonSchemaValidator jsonSchemas;
    private final DurableAgentHostPolicy hostPolicy;
    private final Optional<DurableAgentSessionBinding> session;
    private final Optional<DurableAgentQuestionBinding> question;
    private final Optional<ExecutionRegistration> executionRegistration;

    /**
     * Creates one immutable, Run-pinnable deployment universe.
     *
     * @param agent immutable base Agent definition
     * @param harness borrowed Harness composition used by every Step
     * @param nativeArtifactDigest Host-computed deployment artifact SHA-256
     * @param models exact approved Model implementation universe
     * @param tools exact executable Tool/recovery universe
     * @param hostPolicy exact historically resolvable Host admission semantics
     */
    public DurableAgentDeployment(Agent agent, AgentHarness harness, String nativeArtifactDigest,
            List<DurableModelBinding> models, List<DurableToolBinding> tools, DurableAgentHostPolicy hostPolicy) {
        this(agent, harness, nativeArtifactDigest, models, tools, hostPolicy, Optional.empty());
    }

    /**
     * Creates a deployment pinned to one Host-retained Session snapshot.
     *
     * @param agent immutable base Agent definition
     * @param harness borrowed Harness composition used by every Step
     * @param nativeArtifactDigest Host-computed deployment artifact SHA-256
     * @param models exact approved Model implementation universe
     * @param tools exact executable Tool/recovery universe
     * @param hostPolicy exact historically resolvable Host admission semantics
     * @param session retained Session snapshot and borrowed projection destination
     */
    public DurableAgentDeployment(Agent agent, AgentHarness harness, String nativeArtifactDigest,
            List<DurableModelBinding> models, List<DurableToolBinding> tools, DurableAgentHostPolicy hostPolicy,
            DurableAgentSessionBinding session) {
        this(agent, harness, nativeArtifactDigest, models, tools, hostPolicy,
                Optional.of(Objects.requireNonNull(session, "session")));
    }

    private DurableAgentDeployment(Agent agent, AgentHarness harness, String nativeArtifactDigest,
            List<DurableModelBinding> models, List<DurableToolBinding> tools, DurableAgentHostPolicy hostPolicy,
            Optional<DurableAgentSessionBinding> session) {
        this(agent, harness, nativeArtifactDigest, models, tools, hostPolicy, session, Optional.empty());
    }

    /**
     * Creates exact optional Session and user-question bindings owned by the Host.
     *
     * @param agent immutable base Agent definition
     * @param harness borrowed Harness composition used by every Step
     * @param nativeArtifactDigest Host-computed deployment artifact SHA-256
     * @param models exact approved Model implementation universe
     * @param tools exact executable Tool/recovery universe
     * @param hostPolicy exact historically resolvable Host admission semantics
     * @param session optional retained Session snapshot and projection destination
     * @param question optional authorization for one exact question Tool binding
     */
    public DurableAgentDeployment(Agent agent, AgentHarness harness, String nativeArtifactDigest,
            List<DurableModelBinding> models, List<DurableToolBinding> tools, DurableAgentHostPolicy hostPolicy,
            Optional<DurableAgentSessionBinding> session, Optional<DurableAgentQuestionBinding> question) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.harness = Objects.requireNonNull(harness, "harness");
        this.runtime = harness.runtimeIdentity();
        this.nativeArtifactDigest = DurableBindingIdentities.requireDigest(nativeArtifactDigest, "nativeArtifactDigest");
        this.hostPolicy = Objects.requireNonNull(hostPolicy, "hostPolicy");
        this.session = Objects.requireNonNull(session, "session");
        this.question = Objects.requireNonNull(question, "question");
        this.executionRegistration = Optional.empty();
        this.models = sorted(models, MAX_MODELS, "models",
                Comparator.comparing((DurableModelBinding binding) -> binding.model().provider(), PROVIDER_ORDER));
        this.tools = sorted(tools, MAX_TOOLS, "tools",
                Comparator.comparing((DurableToolBinding binding) -> binding.tool().provider(), PROVIDER_ORDER)
                    .thenComparing(DurableToolBinding::toolName));

        LinkedHashMap<ContributionIdentity, DurableModelBinding> modelIndex = new LinkedHashMap<>();
        for (DurableModelBinding binding : this.models) {
            ContributionIdentity key = binding.model().provider();
            if (modelIndex.putIfAbsent(key, binding) != null) {
                throw new IllegalArgumentException("Duplicate Durable Model binding: " + key);
            }
        }
        ContributionIdentity defaultIdentity =
                ContributionIdentity.of("harness.agent-model:" + this.agent.id().value(), this.agent.version());
        DurableModelBinding defaultModel = modelIndex.get(defaultIdentity);
        if (defaultModel == null) {
            throw new IllegalArgumentException("Durable Model universe must include the Agent default binding");
        }
        if (defaultModel.model().model() != this.agent.model()
                || !defaultModel.model().modelId().equals(this.agent.modelId())
                || !defaultModel.model().capabilities().equals(this.agent.modelCapabilities())) {
            throw new IllegalArgumentException("Durable Agent default Model binding does not match the Agent contract");
        }
        this.modelsByProvider = Map.copyOf(modelIndex);

        LinkedHashMap<ToolKey, DurableToolBinding> toolIndex = new LinkedHashMap<>();
        for (DurableToolBinding binding : this.tools) {
            ToolKey key = new ToolKey(binding.tool().provider(), binding.toolName());
            if (toolIndex.putIfAbsent(key, binding) != null) {
                throw new IllegalArgumentException("Duplicate Durable Tool binding: " + binding.toolName());
            }
        }
        ContributionIdentity agentToolProvider =
                ContributionIdentity.of("harness.agent:" + this.agent.id().value(), this.agent.version());
        for (Tool agentTool : this.agent.tools()) {
            String name = agentTool.spec().name();
            DurableToolBinding binding = toolIndex.get(new ToolKey(agentToolProvider, name));
            if (binding == null) {
                throw new IllegalArgumentException("Durable Tool universe must include Agent Tool: " + name);
            }
            if (!DurableBindingIdentities
                .toolContract(binding.tool().tool())
                .equals(DurableBindingIdentities.toolContract(agentTool))) {
                throw new IllegalArgumentException(
                        "Durable Agent Tool binding does not match the Agent contract: " + name);
            }
        }
        this.toolsByBinding = Map.copyOf(toolIndex);
        this.question.ifPresent(binding -> requireTool(binding.provider(), binding.toolName()));
        this.jsonSchemas = new OfflineJsonSchemaValidator();
        this.tools.forEach(binding -> jsonSchemas.validateToolSchema(binding.tool().tool().spec()));
        this.agent.outputSchema().ifPresent(jsonSchemas::validateOutputSchema);
    }

    /**
     * Creates the registered value without rerunning factories, recapturing Harness generation,
     * or replacing any live Model, Tool, policy, validator or Session attachment.
     */
    private DurableAgentDeployment(DurableAgentDeployment source, ExecutionRegistration registration) {
        this.agent = source.agent;
        this.harness = source.harness;
        this.runtime = source.runtime;
        this.nativeArtifactDigest = source.nativeArtifactDigest;
        this.models = source.models;
        this.tools = source.tools;
        this.modelsByProvider = source.modelsByProvider;
        this.toolsByBinding = source.toolsByBinding;
        this.jsonSchemas = source.jsonSchemas;
        this.hostPolicy = source.hostPolicy;
        this.session = source.session;
        this.question = source.question;
        this.executionRegistration = Optional.of(registration);
    }

    /**
     * Freezes one complete trusted execution registration over this exact deployment.
     * A registered value cannot be rebound; create a new unregistered deployment for a new registration.
     *
     * @param registration trusted registration whose identities must match this deployment
     * @return this value for an identical registration, otherwise a registered immutable copy
     */
    public DurableAgentDeployment withExecutionRegistration(ExecutionRegistration registration) {
        Objects.requireNonNull(registration, "registration");
        if (executionRegistration.isPresent()) {
            if (!executionRegistration.orElseThrow().equals(registration)) {
                throw new IllegalArgumentException("Execution registration is immutable");
            }
            return this;
        }
        registration.validateDeployment(this);
        return new DurableAgentDeployment(this, registration);
    }

    /**
     * @return the exact registered configuration, absent only for the separate preview binding mode
     */
    public Optional<ExecutionRegistration> executionRegistration() {
        return executionRegistration;
    }

    /**
     * @return immutable base Agent definition
     */
    public Agent agent() {
        return agent;
    }

    /**
     * @return borrowed typed Harness composition
     */
    public AgentHarness harness() {
        return harness;
    }

    /**
     * @return currently resolved Harness composition and diagnostic generation
     */
    public HarnessRuntimeIdentity runtime() {
        return runtime;
    }

    /**
     * @return Host-computed deployment artifact SHA-256
     */
    public String nativeArtifactDigest() {
        return nativeArtifactDigest;
    }

    /**
     * @return exact approved Model implementation universe
     */
    public List<DurableModelBinding> models() {
        return models;
    }

    /**
     * Supplies application-owned display progress only to Models without an explicit observer.
     * This immutable copy preserves the original factories, Harness generation, Tool bindings,
     * execution registration and all semantic identities. The caller owns the delivery resource.
     * @param progress bounded application observation owner
     * @return deployment with the same authoritative execution closure
     */
    public DurableAgentDeployment withDefaultModelProgress(
            io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery progress) {
        Objects.requireNonNull(progress, "progress");
        if (models.stream().allMatch(binding -> binding.progress().isPresent())) return this;
        return new DurableAgentDeployment(this, models.stream()
                .map(binding -> binding.progress().isPresent() ? binding : binding.withProgress(progress)).toList());
    }

    private DurableAgentDeployment(DurableAgentDeployment source, List<DurableModelBinding> observedModels) {
        this.agent = source.agent;
        this.harness = source.harness;
        this.runtime = source.runtime;
        this.nativeArtifactDigest = source.nativeArtifactDigest;
        this.models = List.copyOf(observedModels);
        this.modelsByProvider = this.models.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                binding -> binding.model().provider(), binding -> binding));
        this.tools = source.tools;
        this.toolsByBinding = source.toolsByBinding;
        this.jsonSchemas = source.jsonSchemas;
        this.hostPolicy = source.hostPolicy;
        this.session = source.session;
        this.question = source.question;
        this.executionRegistration = source.executionRegistration;
    }

    /**
     * @return exact Tool implementation and recovery universe
     */
    public List<DurableToolBinding> tools() {
        return tools;
    }

    /**
     * @return exact Host policy binding and semantic identity
     */
    public DurableAgentHostPolicy hostPolicy() {
        return hostPolicy;
    }

    /**
     * Returns the exact Session attachment, when this deployment serves a Session Run.
     *
     * @return retained Session binding, or empty when no Session is attached
     */
    public Optional<DurableAgentSessionBinding> session() {
        return session;
    }

    /**
     * Returns the exact Tool binding lowered into a user-question Wait.
     *
     * @return authorized question binding, or empty when no question Tool is authorized
     */
    public Optional<DurableAgentQuestionBinding> question() {
        return question;
    }

    /**
     * Resolves one exact pinned Model binding.
     *
     * @param identity exact Provider identity captured in Step evidence
     * @return matching executable Model binding
     */
    public DurableModelBinding requireModel(ContributionIdentity identity) {
        DurableModelBinding binding = modelsByProvider.get(Objects.requireNonNull(identity, "identity"));
        if (binding == null) {
            throw new IllegalStateException("Selected Model binding is outside the pinned universe: " + identity.id());
        }
        return binding;
    }

    /**
     * Resolves one exact pinned Tool binding.
     *
     * @param provider exact Tool-provider identity captured in Step evidence
     * @param name logical Tool name
     * @return matching executable Tool binding
     */
    public DurableToolBinding requireTool(ContributionIdentity provider, String name) {
        DurableToolBinding binding = toolsByBinding.get(new ToolKey(provider, name));
        if (binding == null) {
            throw new IllegalStateException(
                    "Tool binding is outside the pinned universe: " + provider.id() + '/' + name);
        }
        return binding;
    }

    /**
     * Returns the deployment-scoped offline schema validator.
     *
     * @return validated schema boundary used by Process Actions
     */
    public OfflineJsonSchemaValidator jsonSchemas() {
        return jsonSchemas;
    }

    private record ToolKey(ContributionIdentity provider, String name) {
        ToolKey {
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(name, "name");
        }
    }

    private static <T> List<T> sorted(List<T> values, int maximum, String name, Comparator<? super T> order) {
        Objects.requireNonNull(values, name);
        if (values.size() > maximum) {
            throw new IllegalArgumentException(name + " must not exceed " + maximum);
        }
        List<T> copy = new ArrayList<>(List.copyOf(values));
        if (copy.isEmpty() && name.equals("models")) {
            throw new IllegalArgumentException("models must not be empty");
        }
        copy.sort(order);
        return List.copyOf(copy);
    }
}
