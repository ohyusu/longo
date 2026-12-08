package io.github.ohyusu.longo.durable.binding;

import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Semantic identity of one exact Durable Agent execution universe.
 *
 * <p>The identity is stronger than CompileFlow Process identity and is pinned
 * for a Run. It does not fingerprint JVM bytecode; the Host must retain a
 * deployment exposing the exact historical capabilities. Runtime generation
 * is diagnostic, while the whole deployment artifact identity participates in
 * {@link #digest()} so an enabled external finalization boundary resolves to
 * the same historical application deployment.</p>
 */
public record DurableAgentBindingIdentity(long runtimeGeneration, String runtimeCapabilityDigest, String agentId,
        String agentVersion, String agentContractDigest, String nativeArtifactDigest, List<ModelBindingIdentity> models,
        List<ToolBindingIdentity> tools, String digest) {
    /**
     * Validates a closed identity value.
     *
     * @param runtimeGeneration Host-assigned immutable runtime generation
     * @param runtimeCapabilityDigest exact Harness composition SHA-256
     * @param agentId logical Agent identity
     * @param agentVersion application-controlled Agent version
     * @param agentContractDigest canonical Agent semantic contract SHA-256
     * @param nativeArtifactDigest Host-computed deployment artifact SHA-256
     * @param models complete approved Model implementation identities
     * @param tools complete executable Tool implementation identities
     * @param digest canonical aggregate binding SHA-256
     */
    public DurableAgentBindingIdentity {
        if (runtimeGeneration < 1) {
            throw new IllegalArgumentException("runtimeGeneration must be positive");
        }
        runtimeCapabilityDigest = DurableBindingIdentities.requireDigest(runtimeCapabilityDigest,
                "runtimeCapabilityDigest");
        agentId = text(agentId, "agentId", 256);
        agentVersion = text(agentVersion, "agentVersion", 128);
        agentContractDigest = DurableBindingIdentities.requireDigest(agentContractDigest, "agentContractDigest");
        nativeArtifactDigest = DurableBindingIdentities.requireDigest(nativeArtifactDigest, "nativeArtifactDigest");
        models = List.copyOf(Objects.requireNonNull(models, "models"));
        tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
        digest = DurableBindingIdentities.requireDigest(digest, "digest");
    }

    /**
     * Captures the exact canonical identity of one immutable deployment.
     *
     * @param deployment deployment universe to identify
     * @return canonical closed binding identity
     */
    public static DurableAgentBindingIdentity create(DurableAgentDeployment deployment) {
        DurableAgentDeployment exact = Objects.requireNonNull(deployment, "deployment");
        Agent agent = exact.agent();
        String agentDigest = DurableBindingIdentities.agentContract(agent);
        List<ModelBindingIdentity> modelIdentities = new ArrayList<>();
        for (DurableModelBinding binding : exact.models()) {
            ResolvedModel model = binding.model();
            String sourceArtifact = model.provider().artifactDigest().orElse(binding.implementationDigest());
            modelIdentities.add(
                    new ModelBindingIdentity(model.provider().id(), model.provider().revision(), sourceArtifact,
                            model.modelId(), model.capabilities().toolCalling(), model
                                .capabilities()
                                .structuredOutput(), binding.implementationDigest(), modelPolicy(binding)));
        }
        List<ToolBindingIdentity> toolIdentities = new ArrayList<>();
        for (DurableToolBinding binding : exact.tools()) {
            ResolvedTool tool = binding.tool();
            String sourceArtifact = tool.provider().artifactDigest().orElse(binding.implementationDigest());
            toolIdentities.add(
                    new ToolBindingIdentity(binding.toolName(), tool.provider().id(), tool.provider().revision(),
                            sourceArtifact, binding.implementationDigest(),
                            DurableBindingIdentities.toolContract(tool.tool()),
                            DurableBindingIdentities.recoveryContract(binding.recoveryPlan())));
        }

        StringBuilder canonical = new StringBuilder(
                exact.executionRegistration().isPresent()
                ? "longo-durable-binding-registered-v1\n"
                : "longo-durable-binding\n");
        exact
            .executionRegistration()
            .ifPresent(registration -> {
                registration.validateDeployment(exact);
                DurableBindingIdentities.append(canonical, "execution.registration", registration.digest());
            });
        DurableBindingIdentities.append(canonical, "runtime.capabilities", exact.runtime().capabilityDigest());
        DurableBindingIdentities.append(canonical, "agent.id", agent.id().value());
        DurableBindingIdentities.append(canonical, "agent.version", agent.version());
        DurableBindingIdentities.append(canonical, "agent.contract", agentDigest);
        DurableBindingIdentities.append(canonical, "deployment.artifact", exact.nativeArtifactDigest());
        DurableBindingIdentities.append(canonical, "hostPolicy.binding", exact.hostPolicy().bindingDigest());
        exact.session().ifPresent(session -> {
            DurableBindingIdentities.append(canonical, "session.id", session.sessionId().value());
            DurableBindingIdentities.append(canonical, "session.baseVersion", Long.toString(session.baseVersion()));
            DurableBindingIdentities.append(canonical, "session.history", session.historyDigest());
        });
        exact.question().ifPresent(question -> {
            DurableBindingIdentities.append(canonical, "question.provider", question.provider().id());
            DurableBindingIdentities.append(canonical, "question.revision", question.provider().revision());
            DurableBindingIdentities.append(canonical, "question.artifact",
                    question.provider().artifactDigest().orElse(""));
            DurableBindingIdentities.append(canonical, "question.tool", question.toolName());
            DurableBindingIdentities.append(canonical, "question.window", question.answerWindow().toString());
        });
        for (ModelBindingIdentity model : modelIdentities) {
            DurableBindingIdentities.append(canonical, "model.provider", model.providerId());
            DurableBindingIdentities.append(canonical, "model.revision", model.providerRevision());
            DurableBindingIdentities.append(canonical, "model.sourceArtifact", model.sourceArtifactDigest());
            DurableBindingIdentities.append(canonical, "model.id", model.modelId());
            DurableBindingIdentities.append(canonical, "model.toolCalling", Boolean.toString(model.toolCalling()));
            DurableBindingIdentities.append(canonical, "model.structuredOutput",
                    Boolean.toString(model.structuredOutput()));
            DurableBindingIdentities.append(canonical, "model.implementation", model.implementationDigest());
            DurableBindingIdentities.append(canonical, "model.policy", model.policyDigest());
        }
        for (ToolBindingIdentity tool : toolIdentities) {
            DurableBindingIdentities.append(canonical, "tool.name", tool.toolName());
            DurableBindingIdentities.append(canonical, "tool.provider", tool.providerId());
            DurableBindingIdentities.append(canonical, "tool.revision", tool.providerRevision());
            DurableBindingIdentities.append(canonical, "tool.sourceArtifact", tool.sourceArtifactDigest());
            DurableBindingIdentities.append(canonical, "tool.implementation", tool.implementationDigest());
            DurableBindingIdentities.append(canonical, "tool.contract", tool.contractDigest());
            DurableBindingIdentities.append(canonical, "tool.policy", tool.policyDigest());
        }
        return new DurableAgentBindingIdentity(exact.runtime().generation(), exact.runtime().capabilityDigest(),
                agent.id().value(), agent.version(), agentDigest, exact.nativeArtifactDigest(), modelIdentities,
                toolIdentities, DurableBindingIdentities.digest(canonical.toString()));
    }

    private static String modelPolicy(DurableModelBinding binding) {
        String policy = modelRecoveryPolicy(binding);
        return binding.model().executionScope().map(scope -> {
            StringBuilder canonical = new StringBuilder("longo-scoped-model-policy-v1\n");
            DurableBindingIdentities.append(canonical, "policy", policy);
            DurableBindingIdentities.append(canonical, "executionScope", scope);
            return DurableBindingIdentities.digest(canonical.toString());
        }).orElse(policy);
    }

    private static String modelRecoveryPolicy(DurableModelBinding binding) {
        String recovery = DurableBindingIdentities.recoveryContract(binding.recoveryPlan());
        String policyDigest = binding
            .model()
            .attemptPolicy()
            .map(policy -> {
                StringBuilder canonical = new StringBuilder("longo-model-accounting-v1\n");
                DurableBindingIdentities.append(canonical, "recovery", recovery);
                DurableBindingIdentities.append(canonical, "accounting", policy.identity());
                return DurableBindingIdentities.digest(canonical.toString());
            })
            .orElse(recovery);
        if (binding.responseWindow().isEmpty()) {
            return managedModelPolicy(binding, policyDigest);
        }
        StringBuilder canonical = new StringBuilder("longo-model-response-window-v1\n");
        DurableBindingIdentities.append(canonical, "policy", policyDigest);
        DurableBindingIdentities.append(canonical, "responseWindow", binding
            .responseWindow()
            .orElseThrow()
            .toString());
        return managedModelPolicy(binding, DurableBindingIdentities.digest(canonical.toString()));
    }

    private static String managedModelPolicy(DurableModelBinding binding, String originalPolicy) {
        var contract = ManagedAccountedModels.bindingContract(binding);
        if (contract.isEmpty()) return originalPolicy;
        StringBuilder canonical = new StringBuilder("longo-managed-model-policy-v1\n");
        DurableBindingIdentities.append(canonical, "policy", originalPolicy);
        DurableBindingIdentities.append(canonical, "managedContract", contract.orElseThrow());
        return DurableBindingIdentities.digest(canonical.toString());
    }

    private static String text(String value, String name, int maximum) {
        String checked = Objects.requireNonNull(value, name);
        if (checked.isBlank() || checked.length() > maximum) {
            throw new IllegalArgumentException(name + " must be non-blank and bounded");
        }
        return checked;
    }

    /**
     * Exact provenance and implementation identity of one approved Model.
     */
    public record ModelBindingIdentity(String providerId, String providerRevision, String sourceArtifactDigest,
            String modelId, boolean toolCalling, boolean structuredOutput, String implementationDigest,
            String policyDigest) {
        /**
         * Validates a Model binding identity.
         *
         * @param providerId stable Model binding provider identity
         * @param providerRevision executable-semantics revision
         * @param sourceArtifactDigest Host-computed source artifact SHA-256
         * @param modelId provider-visible Model identity
         * @param toolCalling whether Tool calling is supported
         * @param structuredOutput whether structured output is supported
         * @param implementationDigest exact implementation SHA-256
         * @param policyDigest canonical recovery, accounting and execution-scope contract SHA-256
         */
        public ModelBindingIdentity {
            providerId = text(providerId, "providerId", 256);
            providerRevision = text(providerRevision, "providerRevision", 256);
            sourceArtifactDigest = DurableBindingIdentities.requireDigest(sourceArtifactDigest, "sourceArtifactDigest");
            modelId = text(modelId, "modelId", 256);
            implementationDigest = DurableBindingIdentities.requireDigest(implementationDigest, "implementationDigest");
            policyDigest = DurableBindingIdentities.requireDigest(policyDigest, "policyDigest");
        }
    }

    /**
     * Exact provenance and executable implementation identity of one Tool.
     */
    public record ToolBindingIdentity(String toolName, String providerId, String providerRevision,
            String sourceArtifactDigest, String implementationDigest, String contractDigest, String policyDigest) {
        /**
         * Validates a Tool binding identity.
         *
         * @param toolName provider-visible Tool name
         * @param providerId stable Tool provider identity
         * @param providerRevision executable-semantics revision
         * @param sourceArtifactDigest Host-computed source artifact SHA-256
         * @param implementationDigest exact implementation SHA-256
         * @param contractDigest canonical model-visible contract SHA-256
         * @param policyDigest canonical recovery-policy SHA-256
         */
        public ToolBindingIdentity {
            toolName = text(toolName, "toolName", 128);
            providerId = text(providerId, "providerId", 256);
            providerRevision = text(providerRevision, "providerRevision", 256);
            sourceArtifactDigest = DurableBindingIdentities.requireDigest(sourceArtifactDigest, "sourceArtifactDigest");
            implementationDigest = DurableBindingIdentities.requireDigest(implementationDigest, "implementationDigest");
            contractDigest = DurableBindingIdentities.requireDigest(contractDigest, "contractDigest");
            policyDigest = DurableBindingIdentities.requireDigest(policyDigest, "policyDigest");
        }
    }
}
