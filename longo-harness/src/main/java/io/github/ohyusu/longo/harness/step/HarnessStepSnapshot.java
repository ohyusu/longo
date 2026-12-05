package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.harness.HarnessRuntimeIdentity;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable context and exact executable bindings frozen for one Provider step.
 */
public final class HarnessStepSnapshot {
    private final Instant createdAt;
    private final HarnessRuntimeIdentity runtime;
    private final String digest;
    private final ResolvedModel model;
    private final List<ResolvedContextItem> contextItems;
    private final List<ResolvedTool> tools;
    private final List<AgentMessage> effectiveConversation;
    private final ModelRequest providerRequest;
    private final Map<String, ResolvedTool> toolsByName;
    private final List<StepProblem> problems;
    private final ContextManifest manifest;
    private final StepSourceEvidence sourceEvidence;

    /**
     * Creates the package-owned immutable result of completed materialization.
     *
     * @param createdAt local completion time
     * @param runtime exact Harness runtime generation
     * @param model selected executable model binding
     * @param contextItems resolved contextual facts
     * @param tools resolved executable tool bindings
     * @param effectiveConversation exact provider-visible conversation
     * @param providerRequest exact request frozen for provider admission and dispatch
     * @param problems bounded diagnostics for omitted optional contributions
     */
    HarnessStepSnapshot(Instant createdAt, HarnessRuntimeIdentity runtime, ResolvedModel model,
            List<ResolvedContextItem> contextItems, List<ResolvedTool> tools, List<AgentMessage> effectiveConversation,
            ModelRequest providerRequest, List<StepProblem> problems) {
        this(createdAt, runtime, model, contextItems, tools, effectiveConversation, providerRequest, problems,
                effectiveConversation);
    }

    HarnessStepSnapshot(Instant createdAt, HarnessRuntimeIdentity runtime, ResolvedModel model,
            List<ResolvedContextItem> contextItems, List<ResolvedTool> tools, List<AgentMessage> effectiveConversation,
            ModelRequest providerRequest, List<StepProblem> problems, List<AgentMessage> initialConversation) {
        this(createdAt, runtime, model, contextItems, tools, effectiveConversation, providerRequest, problems,
                initialConversation, StepSourceEvidence.NONE);
    }

    HarnessStepSnapshot(Instant createdAt, HarnessRuntimeIdentity runtime, ResolvedModel model,
            List<ResolvedContextItem> contextItems, List<ResolvedTool> tools, List<AgentMessage> effectiveConversation,
            ModelRequest providerRequest, List<StepProblem> problems, List<AgentMessage> initialConversation,
            StepSourceEvidence sourceEvidence) {
        this.sourceEvidence = Objects.requireNonNull(sourceEvidence, "sourceEvidence");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.model = Objects.requireNonNull(model, "model");
        this.contextItems = List.copyOf(contextItems);
        this.tools = List.copyOf(tools);
        this.effectiveConversation = List.copyOf(effectiveConversation);
        this.providerRequest = Objects.requireNonNull(providerRequest, "providerRequest");
        if (!this.providerRequest.messages().equals(this.effectiveConversation)) {
            throw new IllegalArgumentException("providerRequest messages must equal effectiveConversation");
        }
        List<ModelTool> advertised = this.tools
            .stream()
            .map(tool -> ModelTool.from(tool.tool().spec()))
            .toList();
        if (!this.providerRequest.tools().equals(advertised)) {
            throw new IllegalArgumentException("providerRequest tools must equal exact executable tools");
        }
        this.problems = List.copyOf(problems);
        LinkedHashMap<String, ResolvedTool> indexed = new LinkedHashMap<>();
        for (ResolvedTool resolved : this.tools) {
            String name = resolved.tool().spec().name();
            if (indexed.putIfAbsent(name, resolved) != null) {
                throw new IllegalArgumentException("Duplicate resolved Tool: " + name);
            }
        }
        this.toolsByName = Map.copyOf(indexed);
        if (!this.tools.isEmpty() && !this.model.capabilities().toolCalling()) {
            throw new IllegalArgumentException("Selected Model does not support Tool calling");
        }
        if (this.providerRequest.outputSchema().isPresent() && !this.model.capabilities().structuredOutput()) {
            throw new IllegalArgumentException("Selected Model does not support structured output");
        }
        String originalDigest = StepDigests.digest(runtime, this.model, this.contextItems, this.tools, this.providerRequest,
                this.problems);
        this.digest = sourceEvidence.isEmpty() ? originalDigest
                : InternalMaterialCodec.encode(Map.of(
                    "format", "cfa.source-step/1", "stepDigest", originalDigest, "sources", sourceEvidence.fields()),
                    4 * 1024 * 1024).digest();
        this.manifest = ContextManifest.create(this, initialConversation);
    }

    /**
     * {@return exact original source references bound to this snapshot}
     */
    public StepSourceEvidence sourceEvidence() { return sourceEvidence; }

    /**
     * {@return local observation time of the completed materialization}
     */
    public Instant createdAt() {
        return createdAt;
    }

    /**
     * {@return exact Host runtime generation used for this step}
     */
    public HarnessRuntimeIdentity runtime() {
        return runtime;
    }

    /**
     * {@return deterministic digest of provider revisions and visible values}
     */
    public String digest() {
        return digest;
    }

    /**
     * {@return exact executable Model binding selected for this step}
     */
    public ResolvedModel model() {
        return model;
    }

    /**
     * {@return context facts with exact contributor provenance}
     */
    public List<ResolvedContextItem> contextItems() {
        return contextItems;
    }

    /**
     * {@return exact Tool bindings in stable advertisement order}
     */
    public List<ResolvedTool> tools() {
        return tools;
    }

    /**
     * Looks up the retained executable binding under its exact provider-visible Tool name.
     *
     * @param name exact provider-visible Tool name
     * @return retained binding advertised under the name
     */
    public Optional<ResolvedTool> findTool(String name) {
        return Optional.ofNullable(toolsByName.get(name));
    }

    /**
     * {@return exact executable Tool objects for this step}
     */
    public List<Tool> executableTools() {
        return tools.stream().map(ResolvedTool::tool).toList();
    }

    /**
     * {@return exact Provider-visible messages frozen for this step}
     */
    public List<AgentMessage> effectiveConversation() {
        return effectiveConversation;
    }

    /**
     * {@return the exact immutable request frozen for Provider admission and dispatch}
     */
    public ModelRequest providerRequest() {
        return providerRequest;
    }

    /**
     * {@return bounded diagnostics for atomically omitted optional providers}
     */
    public List<StepProblem> problems() {
        return problems;
    }

    /**
     * {@return payload-free evidence of the complete frozen Provider input}
     */
    public ContextManifest manifest() {
        return manifest;
    }

    /**
     * {@return concise payload-free explanation of the actual frozen input}
     */
    public String explain() {
        return manifest.explain();
    }
}
