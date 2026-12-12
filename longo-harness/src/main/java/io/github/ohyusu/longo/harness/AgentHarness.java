package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.harness.context.ToolTextPreviewProjector;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import io.github.ohyusu.longo.harness.step.ToolTextPreviewGroup;
import io.github.ohyusu.longo.harness.step.StepProblem;
import io.github.ohyusu.longo.harness.step.StepMaterializationException;
import io.github.ohyusu.longo.harness.step.StepDraft;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepAdmissionGate;
import io.github.ohyusu.longo.harness.step.ContributionRequirement;
import io.github.ohyusu.longo.harness.step.ContributionRegistration;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import io.github.ohyusu.longo.harness.tool.ToolExposurePolicy;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.harness.model.StepModelSelector;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.model.ModelSelectionContext;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Explicit composition scope that materializes one immutable Provider-step
 * snapshot from borrowed Context, Tool, Model, and admission contributions.
 * Provider objects retain their own lifecycle; this Harness only freezes their
 * exact outputs and executable bindings for the step.
 */
public final class AgentHarness {
    private final List<ContributionRegistration<ContextContributor>> contextContributors;
    private final List<ContributionRegistration<ContextProjector>> contextProjectors;
    private final List<ContributionRegistration<ToolProvider>> toolProviders;
    private final List<ContributionRegistration<ToolExposurePolicy>> toolExposurePolicies;
    private final List<ResolvedModel> modelCandidates;
    private final ContributionRegistration<StepModelSelector> modelSelector;
    private final List<ContributionRegistration<ModelOptionsContributor>> modelOptionsContributors;
    private final HarnessStepAdmissionGate stepAdmissionGate;
    private final HarnessRuntimeIdentity runtimeIdentity;
    private final HarnessLimits limits;
    private final long maxRequestBytes;
    private final Clock clock;

    private AgentHarness(Builder builder) {
        this.limits = Objects.requireNonNull(builder.limits, "limits");
        this.maxRequestBytes = builder.maxRequestBytes;
        this.clock = Objects.requireNonNull(builder.clock, "clock");
        this.contextContributors = freezeContextContributors(builder.contextContributors,
                limits.maxContextContributors(), "ContextContributor");
        this.contextProjectors = freezeContextProjectors(builder.contextProjectors, limits.maxContextContributors(),
                "ContextProjector");
        this.toolProviders = freezeToolProviders(builder.toolProviders, limits.maxToolProviders(), "ToolProvider");
        this.toolExposurePolicies = freezeToolExposurePolicies(builder.toolExposurePolicies, limits.maxToolProviders(),
                "ToolExposurePolicy");
        this.modelCandidates = freezeModelCandidates(builder.modelCandidates, limits.maxToolProviders());
        this.modelSelector = freezeModelSelector(builder.modelSelector);
        if (!modelCandidates.isEmpty() && modelSelector == null) {
            throw new IllegalStateException("Additional Model candidates require one StepModelSelector");
        }
        this.modelOptionsContributors = freezeModelOptionsContributors(builder.modelOptionsContributors,
                limits.maxContextContributors(), "ModelOptionsContributor");
        this.stepAdmissionGate = builder.stepAdmissionGate;
        this.runtimeIdentity = HarnessRuntimeIdentity.create(builder.runtimeGeneration, contextContributors,
                contextProjectors, toolProviders, toolExposurePolicies, modelCandidates, modelSelector,
                modelOptionsContributors, stepAdmissionGate);
    }

    /**
     * {@return an empty explicit composition builder}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * First-party bridge optimization; does not enable a policy.
     *
     * @return whether this composition contains a registered ToolTextPreviewProjector
     */
    public boolean usesToolTextPreviews() {
        return contextProjectors.stream().anyMatch(r->r.contribution() instanceof ToolTextPreviewProjector);
    }

    /**
     * Returns the exact immutable implementation generation assembled by this
     * Harness. A Run may pin this value before its first dynamic Step is
     * materialized.
     *
     * @return Host-assigned generation and typed composition digest
     */
    public HarnessRuntimeIdentity runtimeIdentity() {
        return runtimeIdentity;
    }

    /**
     * Materializes context and exact Tool objects, applies monotonic Tool
     * presentation, and freezes one model request.
     * No model or Tool dispatch occurs in this method.
     *
     * @param agent immutable base Agent definition
     * @param context bounded facts for this exact step
     * @return all-or-nothing snapshot retaining its exact executable bindings
     */
    public CompletionStage<HarnessStepSnapshot> materializeStep(Agent agent, HarnessStepContext context) {
        return materializeStep(agent, context, List.of(), StepSourceEvidence.NONE);
    }

    /**
     * First-party retained source input, scoped to one exact Step. @hidden
     * Materializes without original READ-preview groups and performs no model or Tool dispatch.
     *
     * @param agent immutable base Agent definition
     * @param context bounded invocation facts for this exact Step
     * @param retained original retained source items, treated as required Context inputs
     * @param sourceEvidence exact original source references retained in the snapshot
     * @return a stage for the all-or-nothing snapshot with its exact executable bindings
     */
    public CompletionStage<HarnessStepSnapshot> materializeStep(Agent agent, HarnessStepContext context,
            List<ResolvedContextItem> retained, StepSourceEvidence sourceEvidence) {
        return materializeStep(agent,context,retained,sourceEvidence,List.of());
    }

    /**
     * First-party original READ result evidence, valid only for this materialization. @hidden
     * Copies retained source inputs, checks their bounds and expiry, and freezes one request.
     * The original owner remains responsible for source authority; no model or Tool is dispatched.
     *
     * @param agent immutable base Agent definition
     * @param context bounded invocation facts for this exact Step
     * @param retained original retained source items, treated as required Context inputs
     * @param sourceEvidence exact original source references retained in the snapshot
     * @param originalReadGroups bounded owner-verified original READ groups for this materialization only
     * @return a stage for the all-or-nothing snapshot, or failure when preparation or admission fails
     */
    public CompletionStage<HarnessStepSnapshot> materializeStep(Agent agent, HarnessStepContext context,
            List<ResolvedContextItem> retained, StepSourceEvidence sourceEvidence,
            List<ToolTextPreviewGroup> originalReadGroups) {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(context, "context");
        final var previewSources=List.copyOf(originalReadGroups);
        if(previewSources.size()>HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES)
            throw new IllegalArgumentException("Original preview sources exceed the Step bound");
        retained = List.copyOf(retained);
        Objects.requireNonNull(sourceEvidence, "sourceEvidence");
        if (retained.size() > limits.maxContextItems()) throw failure("harness.context-limit", "Retained context exceeds Harness limits");
        requireActive(context);

        List<CompletableFuture<Outcome<List<ContextItem>>>> contextStages = new ArrayList<>();
        for (ResolvedContextItem item : retained) {
            if (item.item().expiresAt().filter(value -> !value.isAfter(clock.instant())).isPresent())
                throw failure("memory.source-invalidated", "Required retained context has expired");
            contextStages.add(CompletableFuture.completedFuture(new Outcome<>(item.contributor(),
                    ContributionRequirement.REQUIRED, List.of(item.item()), null)));
        }
        for (ContributionRegistration<ContextContributor> registration : contextContributors) {
            contextStages.add(
                    invoke(registration.identity(), registration.requirement(),
                            () -> registration.contribution().contribute(context), context));
        }
        List<CompletableFuture<Outcome<List<Tool>>>> toolStages = new ArrayList<>();
        ToolProvider agentTools = agentTools(agent);
        requireDistinctAgentProvider(agentTools.identity());
        toolStages.add(
                invoke(agentTools.identity(), ContributionRequirement.REQUIRED, () -> agentTools.tools(context), context));
        for (ContributionRegistration<ToolProvider> registration : toolProviders) {
            toolStages.add(
                    invoke(registration.identity(), registration.requirement(),
                            () -> registration.contribution().tools(context), context));
        }

        List<CompletableFuture<?>> all = new ArrayList<>();
        all.addAll(contextStages);
        all.addAll(toolStages);
        return CompletableFuture
            .allOf(all.toArray(CompletableFuture[]::new))
            .thenApply(ignored -> assemble(agent, context, runtimeIdentity, contextStages, toolStages))
            .thenCompose(draft -> applyToolExposure(draft, toolExposurePolicies, context))
            .thenCompose(draft -> projectContext(draft, contextProjectors, context, previewSources))
            .thenCompose(draft -> selectModel(agent, draft, context))
            .thenCompose(draft -> applyModelOptions(draft, modelOptionsContributors, context))
            .thenCompose(draft -> admitStep(agent, draft, context, sourceEvidence))
            .handle((snapshot, throwable) -> {
                if (throwable != null) {
                    throw new CompletionException(unwrap(throwable));
                }
                return snapshot;
            });
    }

    private StepDraft assemble(Agent agent, HarnessStepContext context, HarnessRuntimeIdentity runtimeIdentity,
            List<CompletableFuture<Outcome<List<ContextItem>>>> contextStages,
            List<CompletableFuture<Outcome<List<Tool>>>> toolStages) {
        requireActive(context);
        List<StepProblem> problems = new ArrayList<>();
        List<ResolvedContextItem> contextItems = new ArrayList<>();
        List<AgentMessage> effectiveConversation = new ArrayList<>(context.conversation());
        Set<ContextIdentity> contextIds = new HashSet<>();
        long contextCharacters = 0;
        // Every Context item in this step is evaluated against one cutoff.
        Instant contextCutoff = clock.instant();

        for (CompletableFuture<Outcome<List<ContextItem>>> stage : contextStages) {
            Outcome<List<ContextItem>> outcome = stage.join();
            if (outcome.failure() != null) {
                handleFailure(outcome, problems);
                continue;
            }
            List<ContextItem> values;
            try {
                values = immutableList(outcome.value(), "ContextContributor result");
            } catch (RuntimeException invalid) {
                handleInvalidProvider(outcome, "harness.context-provider-invalid",
                        "ContextContributor returned invalid context items", problems);
                continue;
            }
            if (values.size() > limits.maxContextItems()) {
                handleInvalidProvider(outcome, "harness.context-provider-limit",
                        "ContextContributor returned too many items", problems);
                continue;
            }
            List<ResolvedContextItem> accepted = new ArrayList<>();
            long providerCharacters = 0;
            for (ContextItem item : values) {
                if (item
                    .expiresAt()
                    .filter(value -> !value.isAfter(contextCutoff))
                    .isPresent()) {
                    continue;
                }
                providerCharacters = Math.addExact(providerCharacters, item.content().length());
                accepted.add(new ResolvedContextItem(outcome.provider(), item));
            }
            if (providerCharacters > limits.maxContextCharacters()) {
                handleInvalidProvider(outcome, "harness.context-provider-characters",
                        "ContextContributor returned too much content", problems);
                continue;
            }
            // Validate the final messages while this entire contribution is still reversible.
            List<AgentMessage> projected = new ArrayList<>(accepted.size());
            try {
                for (ResolvedContextItem resolved : accepted) {
                    Map<String, String> metadata = new LinkedHashMap<>(resolved.item().metadata());
                    metadata.put("harness.provider.id", resolved.contributor().id());
                    metadata.put("harness.provider.revision", resolved.contributor().revision());
                    resolved.contributor().artifactDigest()
                            .ifPresent(value -> metadata.put("harness.provider.artifact", value));
                    String id = "hctx_" + context.turnId().value() + "_" + (contextItems.size() + projected.size());
                    projected.add(AgentMessage.context(MessageId.of(id), resolved.item().content(), metadata));
                }
            } catch (IllegalArgumentException invalid) {
                handleInvalidProvider(outcome, "harness.context-provider-invalid",
                        "Context items cannot carry their contributor provenance", problems);
                continue;
            }
            for (ResolvedContextItem resolved : accepted) {
                ContextIdentity identity = new ContextIdentity(resolved.contributor(), resolved.item().id());
                if (!contextIds.add(identity)) {
                    throw failure("harness.duplicate-context",
                            "Duplicate context item identity: provider=" + resolved.contributor().id() + " item=" + resolved
                                .item()
                                .id());
                }
            }
            contextCharacters = Math.addExact(contextCharacters, providerCharacters);
            if (contextItems.size() + accepted.size() > limits.maxContextItems()
                    || contextCharacters > limits.maxContextCharacters()) {
                throw failure("harness.context-limit", "Materialized context exceeds Harness limits");
            }
            contextItems.addAll(accepted);
            effectiveConversation.addAll(projected);
        }

        List<ResolvedTool> tools = new ArrayList<>();
        for (CompletableFuture<Outcome<List<Tool>>> stage : toolStages) {
            Outcome<List<Tool>> outcome = stage.join();
            if (outcome.failure() != null) {
                handleFailure(outcome, problems);
                continue;
            }
            List<Tool> values;
            try {
                values = immutableList(outcome.value(), "ToolProvider result");
            } catch (RuntimeException invalid) {
                handleInvalidProvider(outcome, "harness.tool-provider-invalid",
                        "ToolProvider returned invalid tools", problems);
                continue;
            }
            if (values.size() > limits.maxTools()) {
                handleInvalidProvider(outcome, "harness.tool-provider-limit", "ToolProvider returned too many tools",
                        problems);
                continue;
            }
            for (Tool tool : values) {
                tools.add(new ResolvedTool(outcome.provider(), tool));
            }
            if (tools.size() > limits.maxTools()) {
                throw failure("harness.tool-limit", "Materialized tools exceed Harness limit");
            }
        }

        Set<String> names = new HashSet<>();
        for (ResolvedTool resolved : tools) {
            if (!names.add(resolved.tool().spec().name())) {
                throw failure("harness.duplicate-tool",
                        "Duplicate provider-visible Tool name: " + resolved.tool().spec().name());
            }
        }
        if (problems.size() > limits.maxProblems()) {
            throw failure("harness.problem-limit", "Optional provider problems exceed Harness limit");
        }
        return new StepDraft(runtimeIdentity, agentModel(agent), contextItems, tools, effectiveConversation,
                agent.modelOptions(), agent.outputSchema(), problems);
    }

    private CompletionStage<StepDraft> selectModel(Agent agent, StepDraft draft, HarnessStepContext context) {
        if (modelSelector == null) {
            return CompletableFuture.completedFuture(draft);
        }
        requireActive(context);
        List<ResolvedModel> candidates = new ArrayList<>(modelCandidates.size() + 1);
        candidates.add(agentModel(agent));
        candidates.addAll(modelCandidates);
        Set<String> identities = new HashSet<>();
        for (ResolvedModel candidate : candidates) {
            if (!identities.add(candidate.provider().id())) {
                throw failure("harness.duplicate-model-candidate",
                        "Duplicate Model candidate id: " + candidate.provider().id());
            }
        }
        ModelSelectionContext selection = new ModelSelectionContext(candidates, draft.contextItems(), draft.tools(),
                draft.effectiveConversation(), context);
        return invoke(modelSelector.identity(), ContributionRequirement.REQUIRED,
                () -> modelSelector.contribution().select(selection), context)
            .thenApply(outcome -> {
                if (outcome.failure() != null) {
                    throw new StepMaterializationException("harness.model-selector-failed",
                            "StepModelSelector failed: " + outcome.provider().id(), outcome.failure());
                }
                ContributionIdentity selected =
                        Objects.requireNonNull(outcome.value(), "StepModelSelector returned no identity");
                ResolvedModel exact = candidates
                    .stream()
                    .filter(candidate -> candidate.provider().equals(selected))
                    .findFirst()
                    .orElseThrow(() -> failure("harness.model-selection-outside-universe",
                            "StepModelSelector selected a Model outside " + "the Host-approved universe: " + selected.id()));
                return draft.selectModel(exact);
            });
    }

    private CompletionStage<StepDraft> applyModelOptions(StepDraft draft,
            List<ContributionRegistration<ModelOptionsContributor>> contributors, HarnessStepContext context) {
        if (contributors.isEmpty()) {
            return CompletableFuture.completedFuture(draft);
        }
        requireActive(context);
        Map<String, Object> locked = draft.modelOptions();
        List<CompletableFuture<Outcome<Map<String, Object>>>> stages = new ArrayList<>(contributors.size());
        for (ContributionRegistration<ModelOptionsContributor> registration : contributors) {
            stages.add(
                    invoke(registration.identity(), registration.requirement(),
                            () -> registration.contribution().contribute(draft.model(), locked, context), context));
        }
        return CompletableFuture
            .allOf(stages.toArray(CompletableFuture[]::new))
            .thenApply(ignored -> reduceModelOptions(draft, stages, context));
    }

    private StepDraft reduceModelOptions(StepDraft draft, List<CompletableFuture<Outcome<Map<String, Object>>>> stages,
            HarnessStepContext context) {
        requireActive(context);
        Map<String, Object> merged = new LinkedHashMap<>(draft.modelOptions());
        List<StepProblem> problems = new ArrayList<>(draft.problems());
        for (CompletableFuture<Outcome<Map<String, Object>>> stage : stages) {
            Outcome<Map<String, Object>> outcome = stage.join();
            if (outcome.failure() != null) {
                handleFailure(outcome, problems);
                continue;
            }
            Map<String, Object> additions;
            try {
                additions = ApiValues.immutableOptions(Objects.requireNonNull(outcome.value(),
                                "ModelOptionsContributor returned a null map"), "ModelOptionsContributor options");
            } catch (RuntimeException invalid) {
                handleInvalidProvider(outcome, "harness.model-options-invalid",
                        "ModelOptionsContributor returned invalid options", problems);
                continue;
            }
            for (Map.Entry<String, Object> addition : additions.entrySet()) {
                String key = addition.getKey();
                if (merged.containsKey(key)) {
                    throw failure("harness.model-option-conflict", "Model option key is already owned: " + key);
                }
            }
            Map<String, Object> tentative = new LinkedHashMap<>(merged);
            tentative.putAll(additions);
            try {
                merged = new LinkedHashMap<>(ApiValues.immutableOptions(tentative, "materialized model options"));
            } catch (RuntimeException invalid) {
                handleInvalidProvider(outcome, "harness.model-options-invalid",
                        "ModelOptionsContributor exceeds option limits", problems);
                continue;
            }
        }
        if (problems.size() > limits.maxProblems()) {
            throw failure("harness.problem-limit", "Optional contribution problems exceed Harness limit");
        }
        return draft.applyModelOptions(merged).recordProblems(problems);
    }

    private CompletionStage<StepDraft> projectContext(StepDraft draft,
            List<ContributionRegistration<ContextProjector>> projectors, HarnessStepContext context,
            List<ToolTextPreviewGroup> previewSources) {
        CompletionStage<StepDraft> stage = CompletableFuture.completedFuture(draft);
        for (ContributionRegistration<ContextProjector> registration : projectors) {
            stage = stage.thenCompose(current -> invoke(registration.identity(), registration.requirement(),
                    () -> registration.contribution() instanceof ToolTextPreviewProjector preview
                        ? preview.projectOwned(current.effectiveConversation(),context,previewSources)
                        : registration.contribution().project(current.effectiveConversation(), context), context)
                .thenApply(outcome -> applyProjection(current, outcome, context)));
        }
        return stage;
    }

    private CompletionStage<StepDraft> applyToolExposure(StepDraft draft,
            List<ContributionRegistration<ToolExposurePolicy>> policies, HarnessStepContext context) {
        if (policies.isEmpty()) {
            return CompletableFuture.completedFuture(draft);
        }
        requireActive(context);
        List<ToolSpec> universe = draft
            .tools()
            .stream()
            .map(resolved -> resolved.tool().spec())
            .toList();
        List<CompletableFuture<Outcome<Set<String>>>> stages = new ArrayList<>(policies.size());
        for (ContributionRegistration<ToolExposurePolicy> registration : policies) {
            stages.add(
                    invoke(registration.identity(), ContributionRequirement.REQUIRED,
                            () -> registration.contribution().exposedToolNames(universe, context), context));
        }
        return CompletableFuture
            .allOf(stages.toArray(CompletableFuture[]::new))
            .thenApply(ignored -> reduceToolExposure(draft, stages, context));
    }

    private StepDraft reduceToolExposure(StepDraft draft, List<CompletableFuture<Outcome<Set<String>>>> stages,
            HarnessStepContext context) {
        requireActive(context);
        Set<String> universe = new HashSet<>();
        for (ResolvedTool resolved : draft.tools()) {
            universe.add(resolved.tool().spec().name());
        }
        Set<String> exposed = new HashSet<>(universe);
        for (CompletableFuture<Outcome<Set<String>>> stage : stages) {
            Outcome<Set<String>> outcome = stage.join();
            if (outcome.failure() != null) {
                throw new StepMaterializationException("harness.tool-exposure-policy-failed",
                        "ToolExposurePolicy failed: " + outcome.provider().id(), outcome.failure());
            }
            Set<String> selected;
            try {
                selected = Set.copyOf(Objects.requireNonNull(outcome.value(), "ToolExposurePolicy returned a null set"));
            } catch (RuntimeException invalid) {
                throw new StepMaterializationException("harness.tool-exposure-policy-invalid",
                        "ToolExposurePolicy returned an invalid name set: " + outcome.provider().id(), invalid);
            }
            if (!universe.containsAll(selected)) {
                Set<String> unknown = new HashSet<>(selected);
                unknown.removeAll(universe);
                throw failure("harness.tool-exposure-expansion",
                        "ToolExposurePolicy cannot add Tool names: " + unknown.stream().sorted().toList());
            }
            exposed.retainAll(selected);
        }
        List<ResolvedTool> visible =
                draft
            .tools()
            .stream()
            .filter(resolved -> exposed.contains(resolved.tool().spec().name()))
            .toList();
        return draft.exposeTools(visible);
    }

    private CompletionStage<HarnessStepSnapshot> admitStep(Agent agent, StepDraft draft, HarnessStepContext context,
            StepSourceEvidence sourceEvidence) {
        requireActive(context);
        validateEffectiveConversation(draft.effectiveConversation(), "harness.effective-transcript-invalid",
                "Harness produced an invalid Provider transcript");
        HarnessStepSnapshot snapshot = draft.freeze(clock.instant(), sourceEvidence);
        long requestBytes = snapshot.manifest().requestEvidence().canonicalBytes();
        if (requestBytes > maxRequestBytes) {
            throw failure("harness.request-byte-limit",
                    "Frozen Provider input exceeds canonical evidence byte limit: " + requestBytes + " > " + maxRequestBytes);
        }
        if (stepAdmissionGate == null) {
            return CompletableFuture.completedFuture(snapshot);
        }
        CompletionStage<AdmissionDecision> admitted;
        try {
            admitted = Objects.requireNonNull(stepAdmissionGate.admit(agent, snapshot, context),
                    "HarnessStepAdmissionGate returned a null stage");
        } catch (RuntimeException failure) {
            admitted = CompletableFuture.failedFuture(failure);
        }
        return withDeadline(admitted.toCompletableFuture().copy(), context.deadline())
            .handle((decision, failure) -> {
                if (failure != null) {
                    Throwable cause = unwrap(failure);
                    if (cause instanceof TimeoutException) {
                        throw new StepMaterializationException("harness.step-admission-timeout",
                                "Harness step admission exceeded the run deadline", cause);
                    }
                    throw new StepMaterializationException("harness.step-admission-failed",
                            "Harness step admission failed", cause);
                }
                requireActive(context);
                AdmissionDecision exact =
                        Objects.requireNonNull(decision, "HarnessStepAdmissionGate returned no decision");
                if (exact.outcome() == AdmissionDecision.Outcome.REJECT) {
                    throw new StepMaterializationException(exact.reasonCode(), exact.explanation());
                }
                return snapshot;
            });
    }

    private StepDraft applyProjection(StepDraft draft, Outcome<List<AgentMessage>> outcome, HarnessStepContext context) {
        if (outcome.failure() != null) {
            if (outcome.requirement() == ContributionRequirement.REQUIRED) {
                throw new StepMaterializationException("harness.required-projector-failed",
                        "Required ContextProjector failed: " + outcome.provider().id(), outcome.failure());
            }
            List<StepProblem> problems = new ArrayList<>(draft.problems());
            problems.add(
                    new StepProblem(outcome.provider(), "harness.optional-projector-omitted",
                            providerFailureSummary(outcome.failure())));
            return recordProblems(draft, problems);
        }
        List<AgentMessage> projected;
        try {
            projected = immutableList(outcome.value(), "ContextProjector result");
        } catch (RuntimeException invalid) {
            List<StepProblem> problems = new ArrayList<>(draft.problems());
            handleInvalidProvider(outcome, "harness.projector-invalid",
                    "ContextProjector returned invalid messages", problems);
            return recordProblems(draft, problems);
        }
        validateProjection(draft.effectiveConversation(), projected, context);
        return draft.projectConversation(projected);
    }

    private StepDraft recordProblems(StepDraft draft, List<StepProblem> problems) {
        if (problems.size() > limits.maxProblems()) {
            throw failure("harness.problem-limit", "Optional provider problems exceed Harness limit");
        }
        return draft.recordProblems(problems);
    }

    private void validateProjection(List<AgentMessage> input, List<AgentMessage> projected, HarnessStepContext context) {
        requireActive(context);
        if (projected.size() > HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES) {
            throw failure("harness.projected-message-limit", "Projected context exceeds 65536 messages");
        }
        boolean inputHasSystem = firstIsSystem(input);
        boolean projectedHasSystem = firstIsSystem(projected);
        if (inputHasSystem && (!projectedHasSystem || !projected.get(0).equals(input.get(0)))) {
            throw failure("harness.system-authority-changed", "ContextProjector cannot replace Kernel system authority");
        }
        if ((!inputHasSystem && projectedHasSystem)
                || projected
                    .stream()
                    .skip(projectedHasSystem ? 1 : 0)
                    .anyMatch(message -> message.role() == MessageRole.SYSTEM)) {
            throw failure("harness.system-authority-injected", "ContextProjector cannot inject SYSTEM messages");
        }
        validateEffectiveConversation(projected, "harness.projected-transcript-invalid",
                "ContextProjector produced an invalid transcript");
    }

    private <T> CompletableFuture<Outcome<T>> invoke(ContributionIdentity provider, ContributionRequirement requirement,
            Supplier<CompletionStage<T>> invocation, HarnessStepContext context) {
        requireActive(context);
        CompletableFuture<T> stage;
        try {
            CompletionStage<T> invoked = Objects.requireNonNull(invocation.get(), "provider returned null stage");
            // Apply Harness timeout policy to a dependent future, never to
            // the provider-owned future itself.
            stage = invoked.toCompletableFuture().copy();
        } catch (RuntimeException failure) {
            stage = CompletableFuture.failedFuture(failure);
        }
        return withDeadline(stage, context.deadline())
            .handle((value, failure) -> new Outcome<>(provider, requirement, value, unwrap(failure)));
    }

    private <T> CompletableFuture<T> withDeadline(CompletableFuture<T> owned, Instant deadline) {
        if (Instant.MAX.equals(deadline)) {
            return owned;
        }
        long remainingMillis;
        try {
            remainingMillis = Math.max(1L, Duration.between(clock.instant(), deadline).toMillis());
        } catch (ArithmeticException overflow) {
            remainingMillis = Long.MAX_VALUE;
        }
        return owned.orTimeout(remainingMillis, TimeUnit.MILLISECONDS);
    }

    private void requireActive(HarnessStepContext context) {
        context.cancellationToken().throwIfCancellationRequested();
        if (!clock.instant().isBefore(context.deadline())) {
            throw failure("harness.step-deadline", "Harness step deadline elapsed before model dispatch");
        }
    }

    private void handleFailure(Outcome<?> outcome, List<StepProblem> problems) {
        if (outcome.requirement() == ContributionRequirement.REQUIRED) {
            throw new StepMaterializationException("harness.required-provider-failed",
                    "Required provider failed: " + outcome.provider().id(), outcome.failure());
        }
        problems.add(
                new StepProblem(outcome.provider(), "harness.optional-provider-omitted",
                        providerFailureSummary(outcome.failure())));
    }

    private void handleInvalidProvider(Outcome<?> outcome, String code, String message, List<StepProblem> problems) {
        if (outcome.requirement() == ContributionRequirement.REQUIRED) {
            throw failure(code, message + ": " + outcome.provider().id());
        }
        problems.add(new StepProblem(outcome.provider(), code, message));
    }

    private static <T> List<T> immutableList(List<T> values, String name) {
        return List.copyOf(Objects.requireNonNull(values, name));
    }

    private static boolean firstIsSystem(List<AgentMessage> messages) {
        return !messages.isEmpty() && messages.get(0).role() == MessageRole.SYSTEM;
    }

    private static void validateEffectiveConversation(List<AgentMessage> messages, String code, String diagnosis) {
        try {
            AgentTranscript.effectiveModelContext(messages);
        } catch (IllegalArgumentException invalid) {
            throw new StepMaterializationException(code, diagnosis, invalid);
        }
    }

    private static String providerFailureSummary(Throwable failure) {
        String type = Objects.requireNonNull(failure, "failure").getClass().getSimpleName();
        return type.isBlank() ? "provider failure" : type;
    }

    private void requireDistinctAgentProvider(ContributionIdentity identity) {
        if (toolProviders
            .stream()
            .anyMatch(provider -> provider.identity().id().equals(identity.id()))) {
            throw failure("harness.duplicate-tool-provider", "Duplicate ToolProvider id: " + identity.id());
        }
    }

    private static ToolProvider agentTools(Agent agent) {
        ContributionIdentity identity = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        List<Tool> tools = agent.tools();
        return new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                return CompletableFuture.completedFuture(tools);
            }
        };
    }

    private static ResolvedModel agentModel(Agent agent) {
        return new ResolvedModel(ContributionIdentity.of("harness.agent-model:" + agent.id().value(), agent.version()),
                agent.model());
    }

    private static List<ContributionRegistration<ContextContributor>> freezeContextContributors(
            Collection<ConfiguredContribution<ContextContributor>> providers, int maximum, String kind) {
        List<ConfiguredContribution<ContextContributor>> copy = checkedCount(providers, maximum, kind);
        Set<String> identities = new HashSet<>();
        List<ContributionRegistration<ContextContributor>> frozen = new ArrayList<>(copy.size());
        for (ConfiguredContribution<ContextContributor> configured : copy) {
            ContextContributor delegate = configured.contribution();
            ContributionIdentity identity = identity(delegate.identity(), identities, kind);
            frozen.add(new ContributionRegistration<>(delegate, identity, configured.requirement()));
        }
        return List.copyOf(frozen);
    }

    private static List<ContributionRegistration<ContextProjector>> freezeContextProjectors(
            Collection<ConfiguredContribution<ContextProjector>> providers, int maximum, String kind) {
        List<ConfiguredContribution<ContextProjector>> copy = checkedCount(providers, maximum, kind);
        Set<String> identities = new HashSet<>();
        List<ContributionRegistration<ContextProjector>> frozen = new ArrayList<>(copy.size());
        for (ConfiguredContribution<ContextProjector> configured : copy) {
            ContextProjector delegate = configured.contribution();
            ContributionIdentity identity = identity(delegate.identity(), identities, kind);
            frozen.add(new ContributionRegistration<>(delegate, identity, configured.requirement()));
        }
        return List.copyOf(frozen);
    }

    private static List<ContributionRegistration<ToolProvider>> freezeToolProviders(
            Collection<ConfiguredContribution<ToolProvider>> providers, int maximum, String kind) {
        List<ConfiguredContribution<ToolProvider>> copy = checkedCount(providers, maximum, kind);
        Set<String> identities = new HashSet<>();
        List<ContributionRegistration<ToolProvider>> frozen = new ArrayList<>(copy.size());
        for (ConfiguredContribution<ToolProvider> configured : copy) {
            ToolProvider delegate = configured.contribution();
            ContributionIdentity identity = identity(delegate.identity(), identities, kind);
            frozen.add(new ContributionRegistration<>(delegate, identity, configured.requirement()));
        }
        return List.copyOf(frozen);
    }

    private static List<ContributionRegistration<ToolExposurePolicy>> freezeToolExposurePolicies(
            Collection<ToolExposurePolicy> policies, int maximum, String kind) {
        List<ToolExposurePolicy> copy = checkedCount(policies, maximum, kind);
        Set<String> identities = new HashSet<>();
        List<ContributionRegistration<ToolExposurePolicy>> frozen = new ArrayList<>(copy.size());
        for (ToolExposurePolicy delegate : copy) {
            ContributionIdentity identity = identity(delegate.identity(), identities, kind);
            frozen.add(new ContributionRegistration<>(delegate, identity, ContributionRequirement.REQUIRED));
        }
        frozen.sort(Comparator.comparing(registration -> registration.identity().id()));
        return List.copyOf(frozen);
    }

    private static List<ResolvedModel> freezeModelCandidates(Collection<ResolvedModel> candidates, int maximum) {
        List<ResolvedModel> copy = checkedCount(candidates, maximum, "Model candidate");
        Set<String> identities = new HashSet<>();
        for (ResolvedModel candidate : copy) {
            identity(candidate.provider(), identities, "Model candidate");
        }
        return copy;
    }

    private static ContributionRegistration<StepModelSelector> freezeModelSelector(StepModelSelector selector) {
        if (selector == null) {
            return null;
        }
        StepModelSelector exact = Objects.requireNonNull(selector, "modelSelector");
        ContributionIdentity identity = Objects.requireNonNull(exact.identity(), "StepModelSelector identity");
        return new ContributionRegistration<>(exact, identity, ContributionRequirement.REQUIRED);
    }

    private static List<ContributionRegistration<ModelOptionsContributor>> freezeModelOptionsContributors(
            Collection<ConfiguredContribution<ModelOptionsContributor>> contributors, int maximum, String kind) {
        List<ConfiguredContribution<ModelOptionsContributor>> copy = checkedCount(contributors, maximum, kind);
        Set<String> identities = new HashSet<>();
        List<ContributionRegistration<ModelOptionsContributor>> frozen = new ArrayList<>(copy.size());
        for (ConfiguredContribution<ModelOptionsContributor> configured : copy) {
            ModelOptionsContributor delegate = configured.contribution();
            ContributionIdentity identity = identity(delegate.identity(), identities, kind);
            frozen.add(new ContributionRegistration<>(delegate, identity, configured.requirement()));
        }
        frozen.sort(Comparator.comparing(registration -> registration.identity().id()));
        return List.copyOf(frozen);
    }

    private static <T> List<T> checkedCount(Collection<T> providers, int maximum, String kind) {
        List<T> copy = List.copyOf(providers);
        if (copy.size() > maximum) {
            throw new IllegalArgumentException(kind + " count exceeds " + maximum);
        }
        return copy;
    }

    private static ContributionIdentity identity(ContributionIdentity identity, Set<String> identities, String kind) {
        ContributionIdentity exact = Objects.requireNonNull(identity, "identity");
        if (!identities.add(exact.id())) {
            throw new IllegalArgumentException("Duplicate " + kind + " id: " + exact.id());
        }
        return exact;
    }

    private static Throwable unwrap(Throwable failure) {
        if (failure instanceof CompletionException completion && completion.getCause() != null) {
            return completion.getCause();
        }
        return failure;
    }

    private static StepMaterializationException failure(String code, String message) {
        return new StepMaterializationException(code, message);
    }

    private record ContextIdentity(ContributionIdentity provider, String itemId) {
        private ContextIdentity {
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(itemId, "itemId");
        }
    }

    /**
     * Explicit composition builder; supplied capability objects are borrowed.
     */
    public static final class Builder {
        private final List<ConfiguredContribution<ContextContributor>> contextContributors = new ArrayList<>();
        private final List<ConfiguredContribution<ContextProjector>> contextProjectors = new ArrayList<>();
        private final List<ConfiguredContribution<ToolProvider>> toolProviders = new ArrayList<>();
        private final List<ToolExposurePolicy> toolExposurePolicies = new ArrayList<>();
        private final List<ResolvedModel> modelCandidates = new ArrayList<>();
        private StepModelSelector modelSelector;
        private final List<ConfiguredContribution<ModelOptionsContributor>> modelOptionsContributors = new ArrayList<>();
        private HarnessStepAdmissionGate stepAdmissionGate;
        private HarnessLimits limits = HarnessLimits.defaults();
        private long maxRequestBytes = 67_108_864L;
        private Clock clock = Clock.systemUTC();
        private long runtimeGeneration = 1L;

        private Builder() {
        }

        /**
         * Registers one required borrowed Context contributor.
         *
         * @param value borrowed Context contributor
         * @return this builder
         */
        public Builder contextContributor(ContextContributor value) {
            return contextContributor(value, ContributionRequirement.REQUIRED);
        }

        private Builder contextContributor(ContextContributor value, ContributionRequirement requirement) {
            contextContributors.add(new ConfiguredContribution<>(value, requirement));
            return this;
        }

        /**
         * Registers one optional borrowed Context contributor.
         *
         * @param value borrowed Context contributor
         * @return this builder
         */
        public Builder optionalContextContributor(ContextContributor value) {
            return contextContributor(value, ContributionRequirement.OPTIONAL);
        }

        /**
         * Registers one required borrowed Context projector.
         *
         * @param value borrowed Context projector
         * @return this builder
         */
        public Builder contextProjector(ContextProjector value) {
            return contextProjector(value, ContributionRequirement.REQUIRED);
        }

        private Builder contextProjector(ContextProjector value, ContributionRequirement requirement) {
            contextProjectors.add(new ConfiguredContribution<>(value, requirement));
            return this;
        }

        /**
         * Registers one optional borrowed Context projector.
         *
         * @param value borrowed Context projector
         * @return this builder
         */
        public Builder optionalContextProjector(ContextProjector value) {
            return contextProjector(value, ContributionRequirement.OPTIONAL);
        }

        /**
         * Registers one required borrowed Tool provider.
         *
         * @param value borrowed Tool provider
         * @return this builder
         */
        public Builder toolProvider(ToolProvider value) {
            return toolProvider(value, ContributionRequirement.REQUIRED);
        }

        private Builder toolProvider(ToolProvider value, ContributionRequirement requirement) {
            toolProviders.add(new ConfiguredContribution<>(value, requirement));
            return this;
        }

        /**
         * Registers one optional borrowed Tool provider.
         *
         * @param value borrowed Tool provider
         * @return this builder
         */
        public Builder optionalToolProvider(ToolProvider value) {
            return toolProvider(value, ContributionRequirement.OPTIONAL);
        }

        /**
         * Registers one borrowed, Developer Preview, fail-closed monotonic Tool
         * presentation policy.
         * Every registered policy sees the same complete Tool universe; their
         * results compose by order-independent intersection.
         *
         * @param value borrowed Tool exposure policy
         * @return this builder
         */
        public Builder toolExposurePolicy(ToolExposurePolicy value) {
            toolExposurePolicies.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * Adds one Host-approved Model binding to the selector universe.
         * The Agent's default binding is always the first candidate.
         *
         * @param value exact approved Model binding
         * @return this builder
         */
        public Builder modelCandidate(ResolvedModel value) {
            modelCandidates.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * Sets the single Model selection strategy for this generation.
         *
         * @param value exclusive selector
         * @return this builder
         */
        public Builder modelSelector(StepModelSelector value) {
            if (modelSelector != null) {
                throw new IllegalStateException("Only one StepModelSelector is supported");
            }
            modelSelector = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Registers one required additive Model option contributor.
         *
         * @param value borrowed contributor
         * @return this builder
         */
        public Builder modelOptionsContributor(ModelOptionsContributor value) {
            return modelOptionsContributor(value, ContributionRequirement.REQUIRED);
        }

        private Builder modelOptionsContributor(ModelOptionsContributor value, ContributionRequirement requirement) {
            modelOptionsContributors.add(new ConfiguredContribution<>(value, requirement));
            return this;
        }

        /**
         * Registers one optional additive Model option contributor.
         *
         * @param value borrowed contributor
         * @return this builder
         */
        public Builder optionalModelOptionsContributor(ModelOptionsContributor value) {
            return modelOptionsContributor(value, ContributionRequirement.OPTIONAL);
        }

        /**
         * Sets the one non-rewriting gate over a fully frozen step.
         *
         * @param value exact step-admission gate
         * @return this builder
         */
        public Builder stepAdmissionGate(HarnessStepAdmissionGate value) {
            if (this.stepAdmissionGate != null) {
                throw new IllegalStateException("Only one HarnessStepAdmissionGate is supported");
            }
            this.stepAdmissionGate = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the structural bounds enforced when this composition materializes a Step.
         *
         * @param value exact structural limits
         * @return this builder
         */
        public Builder limits(HarnessLimits value) {
            this.limits = value;
            return this;
        }

        /**
         * Bounds the complete final Provider request, including instructions,
         * history, resources, Tool schemas, options and structured-output schema.
         * Evaluated after all projections and before step admission or dispatch.
         * The default is 64 MiB of the shared canonical request projection.
         * This is neither a tokenizer context-window limit nor a provider wire
         * byte count; it does not bound temporary materialization memory.
         *
         * @param value positive canonical evidence byte limit
         * @return this builder
         */
        public Builder maxRequestBytes(long value) {
            if (value < 1L) {
                throw new IllegalArgumentException("maxRequestBytes must be positive");
            }
            this.maxRequestBytes = value;
            return this;
        }

        /**
         * Sets the borrowed causal clock used by the Harness.
         *
         * @param value Harness causal clock
         * @return this builder
         */
        public Builder clock(Clock value) {
            this.clock = value;
            return this;
        }

        /**
         * Sets the Host-assigned JVM runtime generation.
         * A native-code or dependency change requires a new runtime/process
         * generation. Dynamic provider output changes are instead captured by
         * the next immutable step snapshot.
         *
         * @param value positive Host-assigned generation
         * @return this builder
         */
        public Builder runtimeGeneration(long value) {
            if (value < 1L) {
                throw new IllegalArgumentException("runtimeGeneration must be positive");
            }
            this.runtimeGeneration = value;
            return this;
        }

        /**
         * Freezes the configured borrowed contributions into one immutable Harness composition.
         *
         * @return immutable explicit composition scope
         */
        public AgentHarness build() {
            return new AgentHarness(this);
        }
    }

    private record Outcome<T>(ContributionIdentity provider, ContributionRequirement requirement, T value,
            Throwable failure) {}

    private record ConfiguredContribution<T>(T contribution, ContributionRequirement requirement) {
        private ConfiguredContribution {
            contribution = Objects.requireNonNull(contribution, "contribution");
            requirement = Objects.requireNonNull(requirement, "requirement");
        }
    }
}
