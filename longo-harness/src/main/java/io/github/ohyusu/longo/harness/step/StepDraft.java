package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.model.projection.ToolResultFactProjection;
import io.github.ohyusu.longo.harness.HarnessRuntimeIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Single-owner mutable state used while one Harness step is assembled.
 *
 * <p>Intermediate contributors operate on this draft. The immutable
 * {@link HarnessStepSnapshot} and its digest are created exactly once, after
 * all rewrites have finished and immediately before admission.
 */
public final class StepDraft {
    private final HarnessRuntimeIdentity runtime;
    private final List<ResolvedContextItem> contextItems;
    private final Optional<JsonOutputSchema> outputSchema;
    private final List<AgentMessage> initialConversation;
    private ResolvedModel model;
    private List<ResolvedTool> tools;
    private List<AgentMessage> effectiveConversation;
    private Map<String, Object> modelOptions;
    private List<StepProblem> problems;
    private boolean frozen;

    /**
     * Starts a mutable, single-use draft from the initially resolved contributions.
     *
     * @param runtime exact Harness runtime generation
     * @param model initially selected model binding
     * @param contextItems resolved contextual facts
     * @param tools initially exposed tool bindings
     * @param effectiveConversation initially projected conversation
     * @param modelOptions initial provider options
     * @param outputSchema requested structured-output contract
     * @param problems initial optional-contribution diagnostics
     */
    public StepDraft(HarnessRuntimeIdentity runtime, ResolvedModel model, List<ResolvedContextItem> contextItems,
            List<ResolvedTool> tools, List<AgentMessage> effectiveConversation, Map<String, Object> modelOptions,
            Optional<JsonOutputSchema> outputSchema, List<StepProblem> problems) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.model = Objects.requireNonNull(model, "model");
        this.contextItems = List.copyOf(contextItems);
        this.tools = List.copyOf(tools);
        this.effectiveConversation = List.copyOf(effectiveConversation);
        this.initialConversation = this.effectiveConversation;
        this.modelOptions = Map.copyOf(modelOptions);
        this.outputSchema = Objects.requireNonNull(outputSchema, "outputSchema");
        this.problems = List.copyOf(problems);
    }

    /**
     * {@return currently selected model binding}
     */
    public ResolvedModel model() {
        return model;
    }

    /**
     * {@return immutable resolved contextual facts}
     */
    public List<ResolvedContextItem> contextItems() {
        return contextItems;
    }

    /**
     * {@return currently exposed tool bindings}
     */
    public List<ResolvedTool> tools() {
        return tools;
    }

    /**
     * {@return current provider-visible conversation}
     */
    public List<AgentMessage> effectiveConversation() {
        return effectiveConversation;
    }

    /**
     * {@return current immutable provider options}
     */
    public Map<String, Object> modelOptions() {
        return modelOptions;
    }

    /**
     * {@return current bounded materialization diagnostics}
     */
    public List<StepProblem> problems() {
        return problems;
    }

    /**
     * Replaces the selected Model binding while this single-owner draft is still mutable.
     *
     * @param value replacement executable model binding
     * @return this mutable draft
     */
    public StepDraft selectModel(ResolvedModel value) {
        requireMutable();
        model = Objects.requireNonNull(value, "model");
        return this;
    }

    /**
     * Copies replacement Tool exposure before this draft is frozen.
     *
     * @param value replacement tool exposure
     * @return this mutable draft
     */
    public StepDraft exposeTools(List<ResolvedTool> value) {
        requireMutable();
        tools = List.copyOf(value);
        return this;
    }

    /**
     * Copies the replacement provider-visible conversation before this draft is frozen.
     *
     * @param value replacement provider-visible conversation
     * @return this mutable draft
     */
    public StepDraft projectConversation(List<AgentMessage> value) {
        requireMutable();
        effectiveConversation = List.copyOf(value);
        return this;
    }

    /**
     * Copies replacement Provider options before this draft is frozen.
     *
     * @param value replacement provider options
     * @return this mutable draft
     */
    public StepDraft applyModelOptions(Map<String, Object> value) {
        requireMutable();
        modelOptions = Map.copyOf(value);
        return this;
    }

    /**
     * Copies replacement bounded diagnostics before this draft is frozen.
     *
     * @param value replacement bounded diagnostics
     * @return this mutable draft
     */
    public StepDraft recordProblems(List<StepProblem> value) {
        requireMutable();
        problems = List.copyOf(value);
        return this;
    }

    /**
     * Freezes this draft exactly once and computes its immutable request identity.
     *
     * @param completedAt local materialization completion time
     * @return immutable step snapshot
     */
    public HarnessStepSnapshot freeze(Instant completedAt) {
        return freeze(completedAt, StepSourceEvidence.NONE);
    }

    /**
     * Freezes original source references before the admission gate. @hidden
     *
     * @param completedAt local materialization completion time
     * @param sourceEvidence exact original source references to retain in the immutable snapshot
     * @return the immutable Step snapshot and its original request inputs
     * @throws IllegalStateException if this draft has already been frozen
     */
    public HarnessStepSnapshot freeze(Instant completedAt, StepSourceEvidence sourceEvidence) {
        requireMutable();
        frozen = true;
        effectiveConversation = effectiveConversation.stream().map(ToolResultFactProjection::forProvider).toList();
        ModelRequest request = new ModelRequest(effectiveConversation,
                tools
                    .stream()
                    .map(tool -> ModelTool.from(tool.tool().spec()))
                    .toList(), modelOptions, outputSchema);
        return new HarnessStepSnapshot(Objects.requireNonNull(completedAt, "completedAt"), runtime, model, contextItems,
                tools, effectiveConversation, request, problems, initialConversation, sourceEvidence);
    }

    private void requireMutable() {
        if (frozen) {
            throw new IllegalStateException("Harness Step draft is already frozen");
        }
    }
}
