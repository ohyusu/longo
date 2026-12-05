package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.harness.step.StepProblem;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Serializer-safe Durable representation of one exact Harness Step.
 *
 * @hidden Process-internal persisted evidence
 */
public record DurableStepEvidence(int schemaVersion, int providerTurn, long runtimeGeneration,
        String runtimeCapabilityDigest, String stepDigest, ContributionIdentity modelProvider, String modelId,
        Map<String, Object> modelOptions, List<Map<String, Object>> conversation, List<VisibleTool> tools,
        List<Problem> problems, StepSourceEvidence sourceEvidence) {
    public static final int SCHEMA_VERSION = 1;
    public DurableStepEvidence {
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported Durable Step evidence schema: " + schemaVersion);
        }
        if (providerTurn < 1 || runtimeGeneration < 1L) {
            throw new IllegalArgumentException("providerTurn and runtimeGeneration must be positive");
        }
        runtimeCapabilityDigest = DurableBindingIdentities.requireDigest(runtimeCapabilityDigest,
                "runtimeCapabilityDigest");
        stepDigest = DurableBindingIdentities.requireDigest(stepDigest, "stepDigest");
        modelProvider = Objects.requireNonNull(modelProvider, "modelProvider");
        modelId = text(modelId, "modelId", 256);
        modelOptions = ApiValues.immutableOptions(modelOptions, "modelOptions");
        conversation = List.copyOf(Objects.requireNonNull(conversation, "conversation"));
        tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
        sourceEvidence = Objects.requireNonNull(sourceEvidence, "sourceEvidence");
    }

    /**
     * Captures one exact materialized Harness Step.
     * @param snapshot immutable Step snapshot
     * @param deployment exact pinned deployment
     * @param providerTurn positive Provider-turn number
     * @return validated portable evidence
     * @hidden Process transition
     */
    public static DurableStepEvidence capture(HarnessStepSnapshot snapshot, DurableAgentDeployment deployment,
            int providerTurn) {
        HarnessStepSnapshot exact = Objects.requireNonNull(snapshot, "snapshot");
        DurableAgentDeployment pinned = Objects.requireNonNull(deployment, "deployment");
        if (!exact.runtime().equals(pinned.runtime())) {
            throw new IllegalStateException("Harness Step escaped its materialization Runtime Generation");
        }
        DurableModelBinding selected = pinned.requireModel(exact.model().provider());
        if (selected.model().model() != exact.model().model()
                || !selected.model().modelId().equals(exact.model().modelId())
                || !selected.model().capabilities().equals(exact.model().capabilities())) {
            throw new IllegalStateException("Selected Model contract drifted inside the pinned universe");
        }

        List<VisibleTool> visible = new ArrayList<>();
        for (ResolvedTool resolved : exact.tools()) {
            DurableToolBinding binding = pinned.requireTool(resolved.provider(), resolved.tool().spec().name());
            if (!binding.tool().provider().equals(resolved.provider())) {
                throw new IllegalStateException("Visible Tool provider drifted: " + binding.toolName());
            }
            String contract = DurableBindingIdentities.toolContract(resolved.tool());
            if (!contract.equals(DurableBindingIdentities.toolContract(binding.tool().tool()))) {
                throw new IllegalStateException("Visible Tool contract drifted: " + binding.toolName());
            }
            visible.add(
                    new VisibleTool(binding.toolName(), resolved.provider(), contract, binding.implementationDigest(),
                            DurableBindingIdentities.recoveryContract(binding.recoveryPlan())));
        }
        List<Problem> encodedProblems = exact.problems().stream().map(DurableStepEvidence::problem).toList();
        DurableStepEvidence evidence = new DurableStepEvidence(SCHEMA_VERSION, providerTurn,
                exact.runtime().generation(), exact.runtime().capabilityDigest(),
                exact.sourceEvidence().isEmpty() ? exact.digest()
                        : WireScalars.digest(exact.digest(), "source step digest").substring(7),
                exact.model().provider(), exact.model().modelId(), exact.providerRequest().options(),
                AgentObservationCodec.encodeMessages(exact.effectiveConversation()), visible, encodedProblems, exact.sourceEvidence());
        if (!evidence.request(pinned).equals(exact.providerRequest())) {
            throw new IllegalStateException("Durable Step evidence does not reconstruct the exact request");
        }
        return evidence;
    }

    /**
     * Reconstructs the exact Provider request.
     * @param deployment exact pinned deployment
     * @return reconstructed request
     * @hidden Process transition
     */
    public ModelRequest request(DurableAgentDeployment deployment) {
        DurableAgentDeployment pinned = Objects.requireNonNull(deployment, "deployment");
        verifyPinnedRuntime(pinned);
        if (conversation.isEmpty()) {
            throw new IllegalStateException("Persisted Step request was compacted after Provider completion");
        }
        DurableModelBinding selected = pinned.requireModel(modelProvider);
        if (!selected.model().modelId().equals(modelId)) {
            throw new IllegalStateException("Persisted Model identity is unavailable");
        }
        List<ModelTool> modelTools = new ArrayList<>(tools.size());
        for (VisibleTool visible : tools) {
            DurableToolBinding binding = visible.resolve(pinned);
            modelTools.add(ModelTool.from(binding.tool().tool().spec()));
        }
        return new ModelRequest(messages(), modelTools, modelOptions, pinned.agent().outputSchema());
    }

    /**
     * Resolves the selected Model binding.
     * @param deployment exact pinned deployment
     * @return exact Model binding
     * @hidden Process transition
     */
    public DurableModelBinding selectedModel(DurableAgentDeployment deployment) {
        verifyPinnedRuntime(deployment);
        DurableModelBinding selected = deployment.requireModel(modelProvider);
        if (!selected.model().modelId().equals(modelId)) {
            throw new IllegalStateException("Persisted Model identity is unavailable");
        }
        return selected;
    }

    public List<AgentMessage> messages() {
        return AgentObservationCodec.decodeMessages(conversation);
    }

    /**
     * Finds a Tool visible in this exact Step.
     * @param name logical Tool name
     * @return visible Tool evidence when present
     * @hidden Process transition
     */
    public Optional<VisibleTool> findTool(String name) {
        return tools
            .stream()
            .filter(tool -> tool.name().equals(name))
            .findFirst();
    }

    /**
     * Drops the provider request transcript after its response has been
     * committed. Tool and finalization phases retain exact executable binding
     * evidence without carrying a second copy of the growing conversation.
     *
     * @return evidence that can resolve bindings but can no longer dispatch the Provider
     */
    public DurableStepEvidence compactAfterProvider() {
        return conversation.isEmpty()
                ? this
                : new DurableStepEvidence(schemaVersion, providerTurn, runtimeGeneration, runtimeCapabilityDigest,
                        stepDigest, modelProvider, modelId, modelOptions, List.of(), tools, problems, sourceEvidence);
    }

    public Map<String, Object> encode() {
        return Map.ofEntries(Map.entry("schemaVersion", schemaVersion), Map.entry("providerTurn", providerTurn),
                Map.entry("runtimeGeneration", runtimeGeneration),
                Map.entry("runtimeCapabilityDigest", runtimeCapabilityDigest), Map.entry("stepDigest", stepDigest),
                Map.entry("modelProvider", provider(modelProvider)), Map.entry("modelId", modelId),
                Map.entry("modelOptions", modelOptions), Map.entry("conversation", conversation),
                Map.entry("tools", tools.stream().map(VisibleTool::encode).toList()),
                Map.entry("problems", problems.stream().map(Problem::encode).toList()),
                Map.entry("sourceEvidence", DurableStepSources.encode(sourceEvidence)));
    }

    /**
     * Decodes and validates persisted Step evidence.
     * @param value portable encoded value
     * @return validated Step evidence
     * @hidden Process serialization
     */
    public static DurableStepEvidence decode(Object value) {
        Map<String, Object> source = AgentObservationCodec.exactMap(value,
                Set.of("schemaVersion", "providerTurn", "runtimeGeneration", "runtimeCapabilityDigest", "stepDigest",
                        "modelProvider", "modelId", "modelOptions", "conversation", "tools", "problems", "sourceEvidence"),
                "currentStep");
        return new DurableStepEvidence(AgentObservationCodec.intValue(source.get("schemaVersion"), "schemaVersion"),
                AgentObservationCodec.intValue(source.get("providerTurn"), "providerTurn"),
                AgentObservationCodec.longValue(source.get("runtimeGeneration"), "runtimeGeneration"),
                AgentObservationCodec.requireString(source.get("runtimeCapabilityDigest"), "runtimeCapabilityDigest"),
                AgentObservationCodec.requireString(source.get("stepDigest"), "stepDigest"),
                decodeProvider(source.get("modelProvider")),
                AgentObservationCodec.requireString(source.get("modelId"), "modelId"),
                AgentObservationCodec.map(source.get("modelOptions"), "modelOptions"),
                mapList(source.get("conversation"), "conversation"),
                list(source.get("tools"), "tools").stream().map(VisibleTool::decode).toList(),
                list(source.get("problems"), "problems").stream().map(Problem::decode).toList(),
                DurableStepSources.decode(source.get("sourceEvidence")));
    }

    private void verifyPinnedRuntime(DurableAgentDeployment deployment) {
        if (!runtimeCapabilityDigest.equals(deployment.runtime().capabilityDigest())) {
            throw new IllegalStateException("Persisted Step requires a different Harness capability composition");
        }
    }

    private static Problem problem(StepProblem value) {
        return new Problem(value.provider(), value.code(), value.message());
    }

    private static Map<String, Object> provider(ContributionIdentity identity) {
        LinkedHashMap<String, Object> value = new LinkedHashMap<>();
        value.put("id", identity.id());
        value.put("revision", identity.revision());
        identity
            .artifactDigest()
            .ifPresent(digest -> value.put("artifactDigest", digest));
        return Map.copyOf(value);
    }

    private static ContributionIdentity decodeProvider(Object value) {
        Map<String, Object> source = AgentObservationCodec.map(value, "provider");
        if (!source.keySet().containsAll(Set.of("id", "revision"))
                || !Set.of("id", "revision", "artifactDigest").containsAll(source.keySet())) {
            throw new IllegalArgumentException("provider contains unsupported fields");
        }
        return new ContributionIdentity(AgentObservationCodec.text(source, "id"), AgentObservationCodec.text(source, "revision"),
                source.containsKey("artifactDigest") ? Optional.of(AgentObservationCodec.text(source, "artifactDigest")) : Optional.empty());
    }

    private static List<?> list(Object value, String name) {
        if (!(value instanceof List<?> values)) {
            throw new IllegalArgumentException(name + " must be a List");
        }
        return values;
    }

    private static List<Map<String, Object>> mapList(Object value, String name) {
        return list(value, name)
            .stream()
            .map(item -> AgentObservationCodec.map(item, name + " item"))
            .toList();
    }

    private static String text(String value, String name, int maximum) {
        String exact = Objects.requireNonNull(value, name);
        if (exact.isBlank() || exact.length() > maximum) {
            throw new IllegalArgumentException(name + " must be non-blank and bounded");
        }
        return exact;
    }

    /**
     * Exact visible Tool implementation evidence.
     * @param name logical Tool name
     * @param provider exact Tool provider
     * @param contractDigest Tool contract SHA-256
     * @param implementationDigest Tool implementation SHA-256
     * @param policyDigest recovery-policy SHA-256
     * @hidden Process-internal evidence
     */
    public record VisibleTool(String name, ContributionIdentity provider, String contractDigest,
            String implementationDigest, String policyDigest) {
        /**
         * Validates exact visible Tool evidence.
         * @param name logical Tool name
         * @param provider exact Tool provider
         * @param contractDigest Tool contract SHA-256
         * @param implementationDigest Tool implementation SHA-256
         * @param policyDigest recovery-policy SHA-256
         * @hidden Process-internal validation
         */
        public VisibleTool {
            name = text(name, "name", 128);
            provider = Objects.requireNonNull(provider, "provider");
            contractDigest = DurableBindingIdentities.requireDigest(contractDigest, "contractDigest");
            implementationDigest = DurableBindingIdentities.requireDigest(implementationDigest, "implementationDigest");
            policyDigest = DurableBindingIdentities.requireDigest(policyDigest, "policyDigest");
        }

        /**
         * Resolves and verifies the executable Tool binding.
         * @param deployment exact pinned deployment
         * @return exact Tool binding
         * @hidden Process transition
         */
        public DurableToolBinding resolve(DurableAgentDeployment deployment) {
            DurableToolBinding binding = deployment.requireTool(provider, name);
            if (!binding.tool().provider().equals(provider)
                    || !implementationDigest.equals(binding.implementationDigest())
                    || !contractDigest.equals(DurableBindingIdentities.toolContract(binding.tool().tool()))
                    || !policyDigest.equals(DurableBindingIdentities.recoveryContract(binding.recoveryPlan()))) {
                throw new IllegalStateException("Persisted exact Tool binding is unavailable: " + name);
            }
            return binding;
        }

        Map<String, Object> encode() {
            return Map.of("name", name, "provider", DurableStepEvidence.provider(provider), "contractDigest",
                    contractDigest, "implementationDigest", implementationDigest, "policyDigest", policyDigest);
        }

        static VisibleTool decode(Object value) {
            Map<String, Object> source = AgentObservationCodec.exactMap(value,
                    Set.of("name", "provider", "contractDigest", "implementationDigest", "policyDigest"), "visibleTool");
            return new VisibleTool(AgentObservationCodec.text(source, "name"), decodeProvider(source.get("provider")),
                    AgentObservationCodec.text(source, "contractDigest"),
                    AgentObservationCodec.text(source, "implementationDigest"),
                    AgentObservationCodec.text(source, "policyDigest"));
        }
    }

    /**
     * Bounded Step-materialization problem evidence.
     * @param provider failing provider
     * @param code stable problem code
     * @param message bounded sanitized message
     * @hidden Process-internal evidence
     */
    public record Problem(ContributionIdentity provider, String code, String message) {
        /**
         * Validates bounded problem evidence.
         * @param provider failing provider
         * @param code stable problem code
         * @param message bounded sanitized message
         * @hidden Process-internal validation
         */
        public Problem {
            provider = Objects.requireNonNull(provider, "provider");
            code = text(code, "code", 128);
            message = text(message, "message", 2_048);
        }

        Map<String, Object> encode() {
            return Map.of("provider", DurableStepEvidence.provider(provider), "code", code, "message", message);
        }

        static Problem decode(Object value) {
            Map<String, Object> source =
                    AgentObservationCodec.exactMap(value, Set.of("provider", "code", "message"), "stepProblem");
            return new Problem(decodeProvider(source.get("provider")), AgentObservationCodec.text(source, "code"),
                    AgentObservationCodec.text(source, "message"));
        }
    }
}
