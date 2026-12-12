package io.github.ohyusu.longo.durable.runtime;

import tools.jackson.databind.json.JsonMapper;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.core.model.ModelAttemptBudgetException;
import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.durable.protocol.DurableAgentInteractions;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.HarnessSourceProjection;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.admission.DurableQuestionRequest;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalRequest;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.effect.DurableToolReconciler;
import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.effect.DurableModelReconciler;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.FinalizationContext;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.admission.ToolAdmissionContext;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionException;
import io.github.ohyusu.longo.api.tool.ToolFailureKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import io.github.ohyusu.longo.core.causal.AgentCausalReducer;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import io.github.ohyusu.longo.core.causal.FinalAdmission;
import io.github.ohyusu.longo.core.causal.ToolResultSemantics;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.StepMaterializationException;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.validation.DurableScheduleTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ArrayList;
import java.util.Set;

/**
 * Internal Agent computation. Only DurableAgentProcessActions is exposed to the Process.
 */
final class DurableAgentActionBridge {
    private static final Set<String> FINAL_CANDIDATE_REQUIRED_FIELDS = Set.of("candidateState");
    private static final Set<String> FINAL_CANDIDATE_OPTIONAL_FIELDS = Set.of("structuredOutput");
    private static final Set<String> STRUCTURED_OUTPUT_FIELDS = Set.of("schemaName", "json");
    private static final Set<String> FINAL_DECISION_FIELDS = Set.of("outcome", "reasonCode", "explanation");
    private static final Set<String> APPROVAL_REQUEST_FIELDS = Set.of("approvalId", "runId", "turnId", "toolCall",
            "toolDescription", "effectKind", "timeout", "approvalPolicy", "reasonCode", "explanation", "deadline");
    private final DurableAgentDeploymentSource deployments;
    private final Clock clock;
    private final DurableEffectAwaiter effectAwaiter;
    private final DurableAgentManagedRuntime managed;

    /**
     * Creates the bridge over an exact Host-owned historical deployment source.
     */
    public DurableAgentActionBridge(DurableAgentDeploymentSource deployments) {
        this(deployments, Clock.systemUTC());
    }

    /**
     * Uses a historical semantic deployment resolver and an authoritative deadline clock.
     */
    public DurableAgentActionBridge(DurableAgentDeploymentSource deployments, Clock clock) {
        this(deployments, clock, DurableAgentManagedRuntime.PREVIEW);
    }

    DurableAgentActionBridge(DurableAgentDeploymentSource deployments, Clock clock, DurableAgentManagedRuntime managed) {
        this.managed = Objects.requireNonNull(managed, "managed");
        this.deployments = Objects.requireNonNull(deployments, "deployments");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.effectAwaiter = new DurableEffectAwaiter(this.clock);
    }

    /**
     * Replayably reserves one Provider turn in the exact persisted frame, or returns a classified terminal frame.
     */
    public DurableAgentFrame prepareStep(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        if (deadlineExpired(frame)) {
            return durationLimit(frame, state);
        }
        if (!frame.currentStep().isEmpty() || !frame.providerResponse().isEmpty()
                || !frame.finalizationCandidate().isEmpty() || !frame.finalizationDecision().isEmpty()
                || frame.toolBatchTruncated() || frame.toolBatchAdmitted() || frame.toolAdmissionIndex() != 0
                || !frame.toolApprovalRequest().isEmpty() || frame.toolIndex() != 0
                || !frame.currentToolCall().isEmpty() || !frame.currentToolResult().isEmpty()
                || !frame.stagedToolMessages().isEmpty()) {
            throw new IllegalStateException("Step preparation requires a clean frame boundary");
        }
        try {
            return frame.withState(DurableAgentStateCodec.encode(state.beginProviderTurn(runtime.limits())));
        } catch (AgentLoopState.Failure known) {
            return terminate(frame, state, known);
        }
    }

    /**
     * Materializes one Step through a manual-recovery Effect. First committed
     * Step evidence wins; continuation replay consumes that committed result
     * instead of reinvoking providers.
     *
     * @param frame frame whose Provider turn has been reserved
     * @param effectId stable CompileFlow Effect identity
     * @return frame containing exact portable Step evidence, or a known failure
     */
    public DurableAgentFrame materializeStep(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        if (deadlineExpired(frame)) {
            return durationLimit(frame, state);
        }
        if (state.phase() != AgentLoopState.Phase.PROVIDER_PENDING || !frame.currentStep().isEmpty()) {
            throw new IllegalStateException("Materialization requires an unmaterialized Provider turn");
        }
        TurnId turnId = turnId(frame.agentRunId(), state.providerTurns());
        HarnessStepContext.Builder contextBuilder = HarnessStepContext
            .builder(runtime.agent().id(), RunId.of(frame.agentRunId()), turnId, deadline(frame))
            .providerTurnNumber(state.providerTurns())
            .cumulativeUsage(state.usage())
            .cancellationToken(() -> deadlineExpired(frame) || Thread.currentThread().isInterrupted())
            .conversation(state.messages())
            .requestMetadata(frame.requestContext())
            .runLimits(runtime.limits());
        if (frame.invocationHistory() == null) {
            runtime
                .deployment()
                .session()
                .ifPresent(session -> contextBuilder.sessionId(session.sessionId()));
        } else {
            contextBuilder.sessionId(SessionId.of(frame
                .invocationHistory()
                .sessionId()));
        }
        HarnessStepContext context = contextBuilder.build();
        try {
            var prepared = Objects.requireNonNull(managed.materializationSources(frame, effectId, context),
                    "materialization sources");
            var projected = HarnessSourceProjection.project(context, prepared);
            HarnessStepSnapshot snapshot = effectAwaiter.awaitMaterialization(runtime
                        .deployment()
                        .harness()
                        .materializeStep(runtime.agent(), projected, prepared.contextItems(), prepared.evidence()), deadline(frame));
            DurableStepEvidence evidence =
                    DurableStepEvidence.capture(snapshot, runtime.deployment(), state.providerTurns());
            return frame.withCurrentStep(evidence.encode());
        } catch (RuntimeException failure) {
            Throwable cause = DurableEffectAwaiter.unwrap(failure);
            if (cause instanceof DurableAgentManagedRuntime.ExecutionRefused refused) return stopAdoption(frame, refused.reasonCode());
            if (cause instanceof StepMaterializationException known) {
                return terminate(frame, state, RunTermination.HOST_FAILURE, known.code(), safeMessage(known));
            }
            throw failure;
        }
    }

    /**
     * Projects an already committed causal prefix; this method performs bounded Session I/O.
     */
    public void projectSession(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        runtime
            .deployment()
            .session()
            .ifPresent(session -> session.project(RunId.of(frame.agentRunId()),
                    state(frame, runtime.limits()).messages(), frame.budgetOrigin()));
    }

    /**
     * Replayably validates committed Step evidence and pinned bindings, returning the unchanged admitted frame.
     */
    public DurableAgentFrame admitStep(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        DurableStepEvidence evidence = step(frame);
        if (state.phase() != AgentLoopState.Phase.PROVIDER_PENDING || evidence.providerTurn() != state.providerTurns()) {
            throw new IllegalStateException("Step evidence does not match the current Provider turn");
        }
        evidence.selectedModel(runtime.deployment());
        evidence.request(runtime.deployment());
        return frame;
    }

    /**
     * Resolves the occurrence-frozen recovery plan for the exact selected
     * Provider binding. This transition is replayable and runs before the
     * Provider Effect is issued.
     *
     * @param frame admitted frame containing the exact Provider request
     * @return closed Kernel recovery plan for this Provider occurrence
     */
    public EffectRecoveryPlan providerRecoveryPlan(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        return step(frame).selectedModel(runtime.deployment()).recoveryPlan();
    }

    /**
     * Provider Effect using the committed exact Step and occurrence-frozen recovery plan.
     *
     * @param frame admitted frame containing the exact provider request
     * @param effectId stable CompileFlow Effect identity
     * @return frame containing the provider response, or a known failure
     */
    public DurableAgentFrame invokeProvider(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        if (deadlineExpired(frame)) {
            throw new IllegalStateException("Provider dispatch deadline expired without a confirmed Effect receipt");
        }
        if (state.phase() != AgentLoopState.Phase.PROVIDER_PENDING) {
            throw new IllegalStateException("Provider Effect requires PROVIDER_PENDING state");
        }
        DurableStepEvidence evidence = step(frame);
        ModelRequest request = evidence.request(runtime.deployment());
        try {
            AgentModelBudget.enforceInput(request, runtime.limits());
        } catch (AgentLoopState.Failure known) {
            return terminate(frame, state, known);
        }
        DurableModelBinding binding = evidence.selectedModel(runtime.deployment());
        Instant deadline = binding
            .effectiveResponseWindow()
            .map(window -> earlier(deadline(frame), clock.instant().plus(window)))
            .orElseGet(() -> deadline(frame));
        // The native await window does not replace the original logical-call budget.
        Instant logicalDeadline = ManagedAccountedModels.bindingContract(binding).isPresent()
                ? deadline(frame) : deadline;
        ModelCallContext context = modelContext(frame, state, logicalDeadline);
        DurableEffectContext attempt = effectContext(frame, effectId, deadline, Optional.empty());
        // Reject a reader whose captured accounting contract changed.
        binding.model().attemptEvidence();
        // Refusing a new attempt does not settle an earlier unacknowledged operation.
        // Original receipt replay happens before this dispatch entry.
        managed.beforeNewExternalInvocation(frame, attempt);
        ModelResponse response;
        try (var progress = binding.openProgress(context, attempt)) {
            response = effectAwaiter.awaitProvider(binding.executor().execute(request, context, attempt, progress), deadline);
        } catch (ModelAttemptBudgetException rejected) {
            return terminate(frame, state.withUnreportedProviderUsage(), RunTermination.LIMIT_REACHED,
                    "budget.model-attempt", safeMessage(rejected));
        } catch (ModelExecutionException known) {
            if (known.kind() == ModelFailureKind.UNKNOWN) {
                throw known;
            }
            AgentLoopState observed = state.recordProviderFailure(known.usage());
            return terminate(frame, observed, knownModelTermination(
                    ManagedAccountedModels.isBudgetFailure(binding, request, context, known),
                    known.errorCode()), known.errorCode(), safeMessage(known));
        } catch (RuntimeException failure) {
            throw new ModelExecutionException(ModelFailureKind.UNKNOWN, "DURABLE_PROVIDER_OUTCOME_UNKNOWN",
                    safeMessage(failure), failure, Optional.empty());
        }
        return frame.withProviderResponse(AgentObservationCodec.encodeResponse(response));
    }

    /**
     * Imports only a committed accounted response, preserving its original acceptance time.
     */
    public Optional<DurableAgentProcessActions.Observation> acceptedProviderOutcome(DurableAgentFrame frame,
            String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        DurableStepEvidence evidence = step(frame);
        var reader = evidence.selectedModel(runtime.deployment()).model().attemptEvidence();
        if (reader.isEmpty()) {
            return Optional.empty();
        }
        AgentLoopState state = state(frame, runtime.limits());
        if (state.phase() != AgentLoopState.Phase.PROVIDER_PENDING) {
            return Optional.empty();
        }
        managed.beforeExternalInvocation(frame, effectContext(frame, effectId, deadline(frame), Optional.empty()));
        return reader
            .orElseThrow()
            .acceptedOutcome(evidence.request(runtime.deployment()), modelContext(frame, state, deadline(frame)))
            .map(accepted -> new DurableAgentProcessActions.Observation(accepted.failureCode().isPresent()
                    ? terminate(frame, state.recordProviderFailure(accepted.usage()),
                            knownModelTermination(ManagedAccountedModels.originalBudgetRejection(
                                    evidence.selectedModel(runtime.deployment()), evidence.request(runtime.deployment()),
                                    modelContext(frame, state, deadline(frame)), accepted), accepted.failureCode().orElseThrow()),
                            accepted.failureCode().orElseThrow(), accepted.failureCode().orElseThrow())
                    : frame.withProviderResponse(AgentObservationCodec.encodeResponse(accepted.response().orElseThrow())),
                    accepted.observedAt()));
    }

    /**
     * Reconciles the uncertain Provider Effect by its stable Effect ID and exact committed request,
     * returning proof of a response, non-execution, or continued uncertainty.
     */
    public EffectReconcileOutcome<DurableAgentFrame> reconcileProvider(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        AgentLoopState state = state(frame, runtime.limits());
        DurableStepEvidence evidence = step(frame);
        DurableModelBinding binding = evidence.selectedModel(runtime.deployment());
        DurableModelReconciler reconciler = binding
            .reconciler()
            .orElseThrow(() -> new IllegalStateException(
                    "Provider has no reconcile adapter: " + binding.model().provider().id()));
        ModelRequest request = evidence.request(runtime.deployment());
        AgentModelBudget.enforceInput(request, runtime.limits());
        Instant deadline = clock.instant().plus(Duration.ofSeconds(30));
        DurableEffectContext attempt = effectContext(frame, effectId, deadline, Optional.empty());
        managed.beforeExternalInvocation(frame, attempt);
        boolean accounted = ManagedAccountedModels.bindingContract(binding).isPresent();
        // The reconciliation probe has its own timeout; an original logical call never receives that fresh deadline.
        Instant logicalDeadline = accounted ? deadline(frame) : deadline;
        EffectReconcileOutcome<ModelResponse> outcome;
        try {
            outcome = Objects.requireNonNull(reconciler.reconcile(request,
                    modelContext(frame, state, logicalDeadline), attempt), "DurableModelReconciler returned null");
        } catch (ModelExecutionException known) {
            if (!accounted || known.kind() == ModelFailureKind.UNKNOWN) throw known;
            return new EffectReconcileOutcome.ConfirmedResult<>(terminate(frame, state.recordProviderFailure(known.usage()),
                    knownModelTermination(ManagedAccountedModels.isBudgetFailure(
                            binding, request, modelContext(frame, state, logicalDeadline), known), known.errorCode()),
                    known.errorCode(), safeMessage(known)));
        }
        if (outcome instanceof EffectReconcileOutcome.ConfirmedResult<ModelResponse> confirmed) {
            ModelResponse response =
                    Objects.requireNonNull(confirmed.value(), "Provider reconciler confirmed a null response");
            return new EffectReconcileOutcome.ConfirmedResult<>(frame.withProviderResponse(AgentObservationCodec.encodeResponse(
                    response)));
        }
        if (outcome instanceof EffectReconcileOutcome.ConfirmedNotExecuted<?>) {
            return new EffectReconcileOutcome.ConfirmedNotExecuted<>();
        }
        return new EffectReconcileOutcome.StillUnknown<>();
    }

    static RunTermination knownModelTermination(boolean originalBudgetRejection, String code) {
        if (!originalBudgetRejection) return RunTermination.MODEL_FAILURE;
        return switch (code) {
            case "budget.usage-unreported", "budget.tokens-unreported", "budget.attempt-evidence-unavailable" ->
                    RunTermination.LIMIT_UNVERIFIABLE;
            case "budget.provider-turns", "budget.physical-attempts", "budget.duration", "budget.cost",
                    "budget.usage-overflow", "budget.input-tokens", "budget.output-tokens", "budget.output-characters" ->
                    RunTermination.LIMIT_REACHED;
            default -> RunTermination.MODEL_FAILURE;
        };
    }

    /**
     * Replayably admits the exact Provider response, returning the next Tool-batch or a terminal frame.
     */
    public DurableAgentFrame reduceProvider(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        if (frame.providerResponse().isEmpty()) {
            throw new IllegalStateException("Provider response is missing");
        }
        AgentLoopState state = state(frame, runtime.limits());
        DurableStepEvidence evidence = step(frame);
        ModelResponse response = AgentObservationCodec.decodeResponse(frame.providerResponse(), "providerResponse");
        AgentCausalReducer.ProviderTransition transition;
        try {
            transition = AgentCausalReducer.reduce(stepAgent(evidence, runtime), state, response, runtime.limits(),
                    runtime.jsonSchemas());
        } catch (AgentLoopState.Failure known) {
            return terminate(frame, state, known);
        }
        if (transition instanceof AgentCausalReducer.Rejected rejected) {
            return terminate(frame, rejected.observedState(), rejected.termination(), rejected.reasonCode(),
                    rejected.message());
        }
        if (transition instanceof AgentCausalReducer.ToolBatch toolBatch) {
            return frame
                .replaceCurrentStep(evidence.compactAfterProvider().encode())
                .beginToolBatch(DurableAgentStateCodec.encode(toolBatch.nextState()), toolBatch.truncated());
        }
        AgentCausalReducer.FinalCandidate finalTransition = (AgentCausalReducer.FinalCandidate) transition;
        FinalAdmission.Candidate finalCandidate = finalTransition.candidate();
        AgentLoopState candidateState = finalCandidate.admit();
        if (runtime.deployment().hostPolicy().finalizationGate().isEmpty()) {
            return frame.complete(DurableAgentStateCodec.encode(candidateState.complete()),
                    finalCandidate.structuredOutput());
        }
        return frame
            .replaceCurrentStep(evidence.compactAfterProvider().encode())
            .beginFinalization(DurableAgentStateCodec.encode(finalTransition.observedState()),
                    encodeFinalizationCandidate(candidateState, finalCandidate.structuredOutput()));
    }

    /**
     * Replayably validates the complete Tool-call batch before any Tool Effect
     * can be issued. A deployment without an external gate is admitted here
     * without manufacturing an unnecessary Effect occurrence.
     *
     * @param frame Tool-batch frame produced by Provider reduction
     * @return admitted frame when no external gate exists, otherwise a validated pending frame
     */
    public DurableAgentFrame prepareToolBatch(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        if (state.phase() != AgentLoopState.Phase.TOOLS_PENDING || frame.toolBatchAdmitted()
                || frame.toolAdmissionIndex() != 0 || !frame.toolApprovalRequest().isEmpty() || frame.toolIndex() != 0
                || !frame.stagedToolMessages().isEmpty()) {
            throw new IllegalStateException("Tool batch preparation requires a fresh TOOLS_PENDING frame");
        }
        if (deadlineExpired(frame)) {
            return durationLimit(frame, state);
        }
        List<ToolCall> calls = pendingCalls(state);
        int firstExecutable = nextExecutableIndex(frame, calls, runtime, 0);
        if (runtime.deployment().hostPolicy().toolAdmissionGate().isEmpty()) {
            for (int index = 0; index < calls.size(); index++) {
                ToolResolution resolution = resolveToolForBatch(frame, calls.get(index), runtime);
                if (resolution.binding() != null && managed.requiresApproval(resolution.binding())) {
                    return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                            RunTermination.HOST_FAILURE, "tool-admission.approval-required",
                            "Strong Tool binding requires an exact approval gate");
                }
            }
        }
        if (firstExecutable == calls.size() || runtime.deployment().hostPolicy().toolAdmissionGate().isEmpty()) {
            return frame.admitToolBatch();
        }
        return frame.beginToolAdmission(firstExecutable);
    }

    /**
     * Evaluates the configured bounded Host gate for the next executable call.
     * Accepted calls advance admission without dispatch. A request for human
     * approval freezes the exact request and routes to the Process Wait.
     *
     * @param frame validated batch awaiting external admission
     * @param effectId stable CompileFlow Effect identity
     * @return admitted frame or a structurally closed terminal rejection
     */
    public DurableAgentFrame admitToolBatch(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        if (state.phase() != AgentLoopState.Phase.TOOLS_PENDING || frame.toolBatchAdmitted()
                || !frame.toolApprovalRequest().isEmpty() || frame.toolIndex() != 0
                || !frame.stagedToolMessages().isEmpty()
                || runtime.deployment().hostPolicy().toolAdmissionGate().isEmpty()) {
            throw new IllegalStateException("Tool admission requires a validated gated batch");
        }
        if (deadlineExpired(frame)) {
            throw new IllegalStateException("Tool admission deadline expired without a confirmed Effect receipt");
        }
        List<ToolCall> calls = pendingCalls(state);
        int index = frame.toolAdmissionIndex();
        if (index >= calls.size()) {
            throw new IllegalStateException("Tool admission index is outside the pending batch");
        }
        ToolCall call = calls.get(index);
        ToolResolution resolution = resolveToolForBatch(frame, call, runtime);
        if (resolution.binding() == null) {
            throw new IllegalStateException("Tool admission index does not identify an executable call");
        }
        managed.beforeNewExternalInvocation(frame, effectContext(frame, effectId, deadline(frame), Optional.empty()));
        var gate = runtime.deployment().hostPolicy().toolAdmissionGate().orElseThrow();
        DurableToolAdmissionDecision decision = effectAwaiter.awaitAdmission(
                gate.admit(toolAdmissionContext(frame, state, call, resolution.binding(), runtime)), deadline(frame));
        if (decision == null) {
            return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                    RunTermination.HOST_FAILURE, "tool-admission.invalid-decision",
                    "Tool-admission gate returned no decision");
        }
        if (decision.outcome() == DurableToolAdmissionDecision.Outcome.REJECT) {
            return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                    RunTermination.REJECTED, decision.reasonCode(), decision.explanation());
        }
        if (managed.requiresApproval(resolution.binding())
                && decision.outcome() != DurableToolAdmissionDecision.Outcome.REQUIRE_APPROVAL) {
            return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                    RunTermination.HOST_FAILURE, "tool-admission.approval-required",
                    "Strong Tool binding cannot bypass exact approval");
        }
        if (decision.outcome() == DurableToolAdmissionDecision.Outcome.REQUIRE_APPROVAL) {
            if (frame.interactionCreatedCount() == DurableAgentInteractions.LIMIT) {
                return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                        RunTermination.LIMIT_REACHED, "interaction.limit", "Per-Turn Interaction limit reached");
            }
            Map<String, Object> request;
            try {
                request = approvalRequest(frame, state, call, resolution.binding(), decision);
            } catch (DurableScheduleTime.InvalidValueException invalid) {
                return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                        RunTermination.HOST_FAILURE, "tool-admission.invalid-deadline",
                        "Tool-admission gate returned an approval deadline outside the native Wait time domain");
            }
            DurableAgentFrame pending = frame.reserveInteraction().awaitToolApproval(request);
            DurableEffectContext preparation = effectContext(frame, effectId, deadline(frame), Optional.empty());
            Optional<String> prepared;
            try {
                prepared = Objects.requireNonNull(managed.prepare(pending, resolution.binding(), call, preparation),
                        "Managed preparation returned null");
            } catch (DurableAgentManagedRuntime.PreparationRejected rejected) {
                // The speculative Wait/ordinal was never committed. Close the original batch and
                // save one replayable admission result, without claiming the business effect absent.
                return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                        RunTermination.REJECTED, rejected.reasonCode(), rejected.getMessage());
            }
            if (managed.requiresApproval(resolution.binding()) && prepared.isEmpty()) {
                throw new IllegalStateException("Strong Tool preparation did not produce a frozen PreparedCall");
            }
            return prepared
                .map(ref -> pending.withPreparedCall(call.id().value(), ref))
                .orElse(pending);
        }
        return advanceToolAdmission(frame, calls, runtime, index);
    }

    /**
     * Replayably applies the authenticated result committed through the active
     * approval Wait after the action has verified its prepared request and receipt.
     * The application observation clock does not reclassify the committed Wait outcome.
     *
     * @param frame frame carrying the exact pending approval request
     * @param outcome closed approval outcome
     * @param actor authenticated actor identity
     * @param reason bounded audit reason
     * @param waitOutcome the committed outcome of that prepared Wait
     * @return advanced admission frame or a terminal rejection
     */
    public DurableAgentFrame applyToolApproval(DurableAgentFrame frame, String outcome, String actor, String reason,
            com.alibaba.compileflow.durable.api.wait.WaitOutcome waitOutcome) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        List<ToolCall> calls = pendingCalls(state);
        int index = frame.toolAdmissionIndex();
        if (state.phase() != AgentLoopState.Phase.TOOLS_PENDING || frame.toolBatchAdmitted()
                || frame.toolApprovalRequest().isEmpty() || index >= calls.size()) {
            throw new IllegalStateException("Tool approval requires one exact pending request");
        }
        ToolCall call = calls.get(index);
        ToolResolution resolution = resolveToolForBatch(frame, call, runtime);
        try {
            if (resolution.binding() == null) {
                throw new IllegalArgumentException("Pending approval no longer identifies an executable Tool");
            }
            validateApprovalRequest(frame, state, call, resolution.binding());
        } catch (RuntimeException invalid) {
            return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                    RunTermination.HOST_FAILURE, "tool-approval.invalid-request",
                    "Frozen Tool approval request was invalid: " + safeMessage(invalid));
        }
        DurableToolApprovalDecision decision;
        try {
            decision = new DurableToolApprovalDecision(DurableToolApprovalDecision.Outcome.valueOf(Objects.requireNonNull(outcome,
                            "toolApprovalOutcome")), actor, reason);
            if (Objects.requireNonNull(waitOutcome, "waitOutcome") == com.alibaba.compileflow.durable.api.wait.WaitOutcome.TIMED_OUT
                    && decision.outcome() != DurableToolApprovalDecision.Outcome.EXPIRED)
                throw new IllegalArgumentException("Approval decision contradicts the committed Wait outcome");
        } catch (RuntimeException invalid) {
            return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                    RunTermination.HOST_FAILURE, "tool-approval.invalid-decision",
                    "Tool approval completion was invalid: " + safeMessage(invalid));
        }
        Instant approvalDeadline = Instant.parse(AgentObservationCodec.text(frame.toolApprovalRequest(), "deadline"));
        Instant runCutoff = deadline(frame).truncatedTo(ChronoUnit.MILLIS);
        if (waitOutcome == com.alibaba.compileflow.durable.api.wait.WaitOutcome.TIMED_OUT
                && approvalDeadline.equals(runCutoff)) {
            return durationLimit(frame, state);
        }
        if (decision.outcome() != DurableToolApprovalDecision.Outcome.APPROVED) {
            String reasonCode =
                    decision.outcome() == DurableToolApprovalDecision.Outcome.EXPIRED
                    ? "approval.expired"
                    : "approval.rejected";
            return admissionFailure(frame, state, calls, immediateResults(frame, calls, runtime), index,
                    RunTermination.REJECTED, reasonCode, decision.reason());
        }
        // The fixed Process already committed COMPLETED against the original prepared deadline.
        // Observation time may be later; it never reclassifies that historical response.
        return advanceToolAdmission(frame, calls, runtime, index);
    }

    /**
     * Evaluates a staged candidate through the deployment's external
     * finalization Effect. The Effect commits only a closed decision; it never
     * mutates reducer state. A timeout or failure after invocation is left to
     * manual Effect recovery because the external occurrence is uncertain.
     *
     * @param frame frame carrying one frozen final candidate
     * @param effectId stable CompileFlow Effect identity
     * @return frame carrying the frozen Host decision
     */
    public DurableAgentFrame invokeFinalization(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState observed = state(frame, runtime.limits());
        if (deadlineExpired(frame)) {
            throw new IllegalStateException("Finalization deadline expired without a confirmed Effect receipt");
        }
        if (frame.finalizationCandidate().isEmpty() || !frame.finalizationDecision().isEmpty()
                || frame.currentStep().isEmpty()) {
            throw new IllegalStateException("Finalization Effect requires one undecided candidate");
        }
        FrozenFinalCandidate candidate = decodeFinalizationCandidate(frame.finalizationCandidate(), observed, runtime);
        AgentLoopState candidateState = candidate.state();
        AgentMessage message = candidateState.messages().get(candidateState.messages().size() - 1);
        FinalizationContext context = new FinalizationContext(RunId.of(frame.agentRunId()), turnId(frame.agentRunId(),
                candidateState.providerTurns()), stepAgent(step(frame), runtime), message, candidateState.messages(), candidateState.usage(), frame.requestContext(), deadline(
                frame), () -> deadlineExpired(frame));
        managed.beforeNewExternalInvocation(frame,effectContext(frame,effectId,deadline(frame),Optional.empty()));
        FinalizationDecision decision = effectAwaiter.awaitFinalization(runtime
                    .deployment()
                    .hostPolicy()
                    .finalizationGate()
                    .orElseThrow()
                    .decide(context), deadline(frame));
        return frame.withFinalizationDecision(encodeFinalizationDecision(decision));
    }

    /**
     * Replayably reduces a frozen candidate and committed decision: ACCEPT/REJECT terminates;
     * CONTINUE returns a clean next-turn frame.
     */
    public DurableAgentFrame reduceFinalization(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        if (frame.finalizationCandidate().isEmpty() || frame.finalizationDecision().isEmpty()) {
            throw new IllegalStateException("Finalization reduction requires a candidate and decision");
        }
        AgentLoopState observed = state(frame, runtime.limits());
        FrozenFinalCandidate candidate = decodeFinalizationCandidate(frame.finalizationCandidate(), observed, runtime);
        FinalizationDecision decision = decodeFinalizationDecision(frame.finalizationDecision());
        return switch (decision.outcome()) {
            case ACCEPT -> frame.complete(DurableAgentStateCodec.encode(candidate.state().complete()),
                    candidate.structuredOutput());
            case CONTINUE -> {
                AgentMessage feedback = finalizationFeedback(frame, candidate.state(), decision);
                AgentLoopState continued = candidate.state().continueAfterFinal(List.of(feedback));
                yield frame.continueAfterFinalization(DurableAgentStateCodec.encode(continued));
            }
            case REJECT -> frame.terminate(DurableAgentStateCodec.encode(observed), RunTermination.REJECTED,
                    decision.reasonCode(), decision.explanation());
        };
    }

    /**
     * Replayably validates the next Tool's exact binding and visibility before dispatch,
     * returning a known rejection or an exact Tool call.
     */
    public DurableAgentFrame prepareTool(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        AgentLoopState state = state(frame, runtime.limits());
        if (state.phase() != AgentLoopState.Phase.TOOLS_PENDING) {
            throw new IllegalStateException("Tool preparation requires TOOLS_PENDING state");
        }
        if (!frame.toolBatchAdmitted()) {
            throw new IllegalStateException("Tool execution requires complete batch admission");
        }
        ToolCall call = pendingCalls(state).get(frame.toolIndex());
        if (frame.toolBatchTruncated()) {
            return frame
                .selectTool(AgentObservationCodec.encodeToolCall(call))
                .withToolResult(AgentObservationCodec.encodeToolResult(ToolResult.failure("TOOL_ARGUMENTS_TRUNCATED",
                        "Tool call was not executed because the provider response ended at its output limit; " + "issue a complete call")));
        }
        DurableStepEvidence.VisibleTool visible = step(frame).findTool(call.toolName()).orElse(null);
        if (visible == null) {
            return frame
                .selectTool(AgentObservationCodec.encodeToolCall(call))
                .withToolResult(AgentObservationCodec.encodeToolResult(ToolResult.failure("TOOL_NOT_FOUND",
                        "Tool was not visible in this exact Step: " + call.toolName())));
        }
        DurableToolBinding binding = visible.resolve(runtime.deployment());
        OfflineJsonSchemaValidator.Validation validation =
                runtime.jsonSchemas().validateToolArguments(binding.tool().tool().spec(), call.input());
        if (!validation.valid()) {
            return frame
                .selectTool(AgentObservationCodec.encodeToolCall(call))
                .withToolResult(AgentObservationCodec.encodeToolResult(ToolResult.failure("TOOL_ARGUMENTS_INVALID",
                        validation.explanation())));
        }
        if (binding.tool().tool().effectKind() == EffectKind.WRITE
                && priorWriteFailed(frame, state, runtime)) {
            return frame
                .selectTool(AgentObservationCodec.encodeToolCall(call))
                .withToolResult(AgentObservationCodec.encodeToolResult(ToolResult.failure("TOOL_BATCH_SKIPPED_AFTER_"
                        + "WRITE_FAILURE",
                        "Tool was not executed because an earlier write in the same model batch failed")));
        }
        return frame.selectTool(AgentObservationCodec.encodeToolCall(call));
    }

    /**
     * Resolves the closed recovery fact selected by {@link #prepareTool}.
     * This replayable transition runs before the Tool occurrence is issued.
     *
     * @param frame frame containing the exact selected Tool call
     * @return closed Kernel recovery plan for this occurrence
     */
    public EffectRecoveryPlan recoveryPlan(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        return exactTool(frame, runtime).binding().recoveryPlan();
    }

    /**
     * True only for the exact Host-authorized question binding in this committed Step.
     */
    public boolean isQuestion(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        ExactTool exact = exactTool(frame, runtime);
        return runtime
            .deployment()
            .question()
            .filter(question -> question.provider().equals(exact.binding().tool().provider())
                    && question.toolName().equals(exact.binding().toolName()))
            .isPresent();
    }

    public Instant questionDeadline(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        return earlier(deadline(frame),
                clock.instant().plus(runtime.deployment().question().orElseThrow().answerWindow()))
            .truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * Reads only frozen Tool arguments, never an ambient or process-local question broker.
     */
    public DurableQuestionRequest questionRequest(DurableAgentFrame frame, Instant questionDeadline) {
        RuntimeBinding runtime = resolve(frame);
        if (!isQuestion(frame) || questionDeadline.isAfter(deadline(frame))) {
            throw new IllegalArgumentException("Question does not match the exact admitted binding and deadline");
        }
        ToolCall call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        var body = JsonMapper.builder().build().readTree(call.input().raw());
        if (body == null || !body.isObject()
                || body
                    .properties()
                    .stream()
                    .anyMatch(field -> !Set.of("question", "options", "allowFreeText").contains(field.getKey()))
                || !body.path("question").isString()) {
            throw new IllegalArgumentException("Question input is malformed");
        }
        List<String> options = new ArrayList<>();
        if (body.has("options")) {
            if (!body.get("options").isArray() || body.get("options").size() > 8) {
                throw new IllegalArgumentException("Question options are malformed");
            }
            for (var option : body.get("options")) {
                if (!option.isString()) {
                    throw new IllegalArgumentException("Question option must be text");
                }
                options.add(option.asString());
            }
        }
        if (body.has("allowFreeText") && !body.get("allowFreeText").isBoolean()) {
            throw new IllegalArgumentException("Question free-text policy must be boolean");
        }
        String interactionId = "question:" + call.id().value();
        if (interactionId.length() > 160) {
            interactionId = "question:" + DurableBindingIdentities.digest(call.id().value());
        }
        return new DurableQuestionRequest(RunId.of(frame.agentRunId()),
                turnId(frame.agentRunId(), state(frame, runtime.limits()).providerTurns()), call.id(), interactionId,
                body.get("question").asString(), options,
                !body.has("allowFreeText") || body.get("allowFreeText").booleanValue(), questionDeadline);
    }

    public DurableAgentFrame applyQuestion(DurableAgentFrame frame, DurableQuestionAnswer answer, boolean expired,
            Instant questionDeadline) {
        RuntimeBinding runtime = resolve(frame);
        DurableQuestionRequest request = questionRequest(frame, questionDeadline);
        ToolResult result;
        if (expired) {
            result = ToolResult.failure("question.unanswered", "The user question expired without an answer");
        } else {
            request.requireAnswer(answer);
            result = ToolResult.successJson(JsonMapper
                .builder()
                .build()
                .writeValueAsString(Map.of("answer", answer.value())));
        }
        return frame.withToolResult(AgentObservationCodec.encodeToolResult(
                DurableToolResults.validate(exactTool(frame, runtime).tool(), result, runtime.jsonSchemas())));
    }

    /**
     * Reads the final admitted Tool invocation from its immutable original frame.
     * @param frame original TOOL frame
     * @return exact invocation, including approved arguments and original identities
     */
    public ToolInvocation toolInvocation(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        exactTool(frame, runtime);
        return invocation(frame, AgentObservationCodec.decodeToolCall(frame.currentToolCall()), runtime);
    }

    /**
     * Validates trusted original-operation evidence without dispatching a Tool.
     * Authentication and operation correlation belong to the calling Host.
     * @param frame original TOOL frame
     * @param result verified known Tool result
     * @return original frame carrying only the validated observation
     */
    public DurableAgentFrame confirmedToolResult(DurableAgentFrame frame, ToolResult result) {
        RuntimeBinding runtime = resolve(frame);
        ToolResult known = Objects.requireNonNull(result, "result");
        if (known.outcome() == ToolResult.Outcome.UNKNOWN) {
            throw new IllegalArgumentException("UNKNOWN is not Tool completion evidence");
        }
        return frame.withToolResult(AgentObservationCodec.encodeToolResult(
                DurableToolResults.validate(exactTool(frame, runtime).tool(), known, runtime.jsonSchemas())));
    }

    /**
     * Executes the selected exact Tool through the generic Tool Effect.
     *
     * @param frame frame containing the selected Tool call and route
     * @param effectId stable CompileFlow Effect identity
     * @return frame containing one proven Tool result
     */
    public DurableAgentFrame executeTool(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        AgentLoopState state = state(frame, runtime.limits());
        if (deadlineExpired(frame)) {
            throw new IllegalStateException("Tool dispatch deadline expired without a confirmed Effect receipt");
        }
        ExactTool exact = exactTool(frame, runtime);
        ToolCall call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        ToolInvocation invocation = invocation(frame, call, runtime);
        Instant attemptDeadline = earlier(deadline(frame), clock.instant().plus(exact.tool().timeout()));
        DurableEffectContext attempt =
                effectContext(frame, effectId, attemptDeadline, frame.preparedCall(call.id().value()));
        // This veto describes only the new attempt, not the original business outcome.
        // Propagate it so CF preserves uncertainty instead of committing a skipped-tool receipt.
        managed.beforeNewExternalInvocation(frame, attempt);
        ToolResult result;
        try {
            result = Objects.requireNonNull(managed.dispatchTool(frame, exact.binding(), invocation, attempt),
                    "DurableToolExecutor returned null");
        } catch (ToolExecutionException known) {
            if (known.kind() == ToolFailureKind.UNKNOWN) {
                throw known;
            }
            result = ToolResult.failure(known.errorCode(), safeMessage(known));
        }
        if (result.outcome() == ToolResult.Outcome.UNKNOWN) {
            throw new ToolExecutionException(ToolFailureKind.UNKNOWN, result.errorCode(),
                    ToolResultSemantics.diagnosticSummary(result));
        }
        result = DurableToolResults.validate(exact.tool(), result, runtime.jsonSchemas());
        return frame.withToolResult(AgentObservationCodec.encodeToolResult(result));
    }

    /**
     * Reconciles the uncertain generic Tool Effect by its stable Effect ID and exact frame,
     * returning proof of a result, non-execution, or continued uncertainty.
     */
    public EffectReconcileOutcome<DurableAgentFrame> reconcileTool(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = verifyEffect(frame, effectId);
        ExactTool exact = exactTool(frame, runtime);
        DurableToolReconciler reconciler = exact
            .binding()
            .reconciler()
            .orElseThrow(() -> new IllegalStateException("Tool has no reconcile adapter: " + exact
                        .binding()
                        .toolName()));
        ToolCall call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        DurableEffectContext attempt = effectContext(frame, effectId, clock.instant().plus(Duration.ofSeconds(30)),
                frame.preparedCall(call.id().value()));
        managed.beforeExternalInvocation(frame, attempt);
        EffectReconcileOutcome<ToolResult> outcome = Objects.requireNonNull(reconciler.reconcile(invocation(frame, call,
                                runtime), attempt), "DurableToolReconciler returned null");
        if (outcome instanceof EffectReconcileOutcome.ConfirmedResult<ToolResult> confirmed) {
            ToolResult result = Objects.requireNonNull(confirmed.value(), "Reconciler confirmed a null result");
            if (result.outcome() == ToolResult.Outcome.UNKNOWN) {
                return new EffectReconcileOutcome.StillUnknown<>();
            }
            result = DurableToolResults.validate(exact.tool(), result, runtime.jsonSchemas());
            return new EffectReconcileOutcome.ConfirmedResult<>(frame.withToolResult(AgentObservationCodec.encodeToolResult(
                    result)));
        }
        if (outcome instanceof EffectReconcileOutcome.ConfirmedNotExecuted<?>) {
            return new EffectReconcileOutcome.ConfirmedNotExecuted<>();
        }
        return new EffectReconcileOutcome.StillUnknown<>();
    }

    /**
     * Replayably stages a correlated transcript message for the frame's proven Tool result.
     */
    public DurableAgentFrame acceptTool(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        ToolCall call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        ToolResult result = AgentObservationCodec.decodeToolResult(frame.currentToolResult());
        boolean completesRun =
                result.outcome() == ToolResult.Outcome.SUCCEEDED && exactTool(frame, runtime).tool().completesRun();
        ToolResultSemantics.Decision decision = ToolResultSemantics.classify(result, completesRun);
        DurableAgentFrame staged = frame.stageToolMessage(AgentObservationCodec.encodeMessage(toolMessage(frame, call, result)));
        if (!(decision instanceof ToolResultSemantics.Continue)) {
            AgentLoopState closed = closeWithSkippedSuffix(staged, state,
                    "Tool was not executed because an earlier tool ended the run");
            if (decision instanceof ToolResultSemantics.Stop stopped) {
                return staged.terminate(DurableAgentStateCodec.encode(closed), stopped.termination(),
                        stopped.reasonCode(), stopped.reason());
            }
            ToolResultSemantics.Complete completion = (ToolResultSemantics.Complete) decision;
            MessageId messageId = MessageId.of(
                    "dcompletion_"
                    + DurableBindingIdentities
                                .digest(frame.agentRunId() + "\ntool-completion\n" + call.id().value())
                                .substring(0, 48));
            AgentMessage finalMessage = ToolResultSemantics.completionMessage(messageId, call, completion);
            return staged.complete(DurableAgentStateCodec.encode(closed.completeAfterTool(finalMessage)));
        }
        return staged;
    }

    /**
     * Replayably closes the complete Provider ToolCall batch and returns a clean next-Step frame.
     */
    public DurableAgentFrame completeToolBatch(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (frame.done()) {
            return frame;
        }
        AgentLoopState state = state(frame, runtime.limits());
        if (state.phase() == AgentLoopState.Phase.READY_FOR_PROVIDER && frame.currentStep().isEmpty()
                && frame.providerResponse().isEmpty() && frame.finalizationCandidate().isEmpty()
                && frame.finalizationDecision().isEmpty() && !frame.toolBatchTruncated() && !frame.toolBatchAdmitted()
                && frame.toolIndex() == 0 && frame.currentToolCall().isEmpty() && frame.currentToolResult().isEmpty()
                && frame.stagedToolMessages().isEmpty()) {
            return frame;
        }
        List<AgentMessage> results = frame
            .stagedToolMessages()
            .stream()
            .map(AgentObservationCodec::decodeMessage)
            .toList();
        AgentLoopState next = state.completeToolBatch(results);
        return frame.completeToolBatch(DurableAgentStateCodec.encode(next));
    }

    /**
     * Validates and copies the terminal frame into the Process return variable.
     */
    public DurableAgentFrame finish(DurableAgentFrame frame) {
        RuntimeBinding runtime = resolve(frame);
        if (!frame.done()) {
            throw new IllegalStateException("Durable Agent is not completed");
        }
        AgentLoopState state = state(frame, runtime.limits());
        if ((frame.outcome().termination() == RunTermination.COMPLETED) != (state.phase() == AgentLoopState.Phase.COMPLETED)) {
            throw new IllegalStateException("Durable Agent outcome does not match its loop state");
        }
        return frame;
    }

    private static Map<String, Object> encodeFinalizationCandidate(AgentLoopState candidateState,
            Optional<StructuredOutput> structuredOutput) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("candidateState", DurableAgentStateCodec.encode(candidateState));
        structuredOutput.ifPresent(output -> result.put("structuredOutput",
                Map.of("schemaName", output.schemaName(), "json", output.json())));
        return Map.copyOf(result);
    }

    private FrozenFinalCandidate decodeFinalizationCandidate(Map<String, Object> value, AgentLoopState observed,
            RuntimeBinding runtime) {
        Map<String, Object> source = AgentObservationCodec.map(value, "finalizationCandidate");
        if (!source.keySet().containsAll(FINAL_CANDIDATE_REQUIRED_FIELDS)) {
            throw new IllegalArgumentException("finalizationCandidate is missing required fields");
        }
        Set<String> allowed = new HashSet<>(FINAL_CANDIDATE_REQUIRED_FIELDS);
        allowed.addAll(FINAL_CANDIDATE_OPTIONAL_FIELDS);
        if (!allowed.containsAll(source.keySet())) {
            throw new IllegalArgumentException("finalizationCandidate contains unsupported fields");
        }
        AgentLoopState candidate = DurableAgentStateCodec.decode(AgentObservationCodec.map(source.get("candidateState"),
                        "finalizationCandidate.candidateState"), runtime.limits());
        validateCandidateTransition(observed, candidate);
        Optional<StructuredOutput> structured = source.containsKey("structuredOutput")
                ? Optional.of(decodeStructuredOutput(source.get("structuredOutput")))
                : Optional.empty();
        validateStructuredCandidate(candidate, structured, runtime.agent(), runtime.jsonSchemas());
        return new FrozenFinalCandidate(candidate, structured);
    }

    private static StructuredOutput decodeStructuredOutput(Object value) {
        Map<String, Object> source = AgentObservationCodec.exactMap(value, STRUCTURED_OUTPUT_FIELDS, "structuredOutput");
        return new StructuredOutput(AgentObservationCodec.text(source, "schemaName"), AgentObservationCodec.text(source, "json"));
    }

    private static void validateCandidateTransition(AgentLoopState observed, AgentLoopState candidate) {
        if (observed.phase() != AgentLoopState.Phase.PROVIDER_PENDING
                || candidate.phase() != AgentLoopState.Phase.FINAL_PENDING
                || !observed.usage().equals(candidate.usage()) || observed.providerTurns() != candidate.providerTurns()
                || observed.toolCalls() != candidate.toolCalls()
                || observed.outputCharacters() != candidate.outputCharacters()
                || candidate.messages().size() != observed.messages().size() + 1
                || !candidate.messages().subList(0, observed.messages().size()).equals(observed.messages())) {
            throw new IllegalArgumentException("Frozen finalization candidate does not extend the observed state");
        }
    }

    private static void validateStructuredCandidate(AgentLoopState candidate, Optional<StructuredOutput> structured,
            Agent agent, OfflineJsonSchemaValidator jsonSchemas) {
        AgentMessage message = candidate.messages().get(candidate.messages().size() - 1);
        if (structured.isPresent() != agent.outputSchema().isPresent()) {
            throw new IllegalArgumentException("Frozen structured output does not match the Agent contract");
        }
        if (structured.isEmpty()) {
            return;
        }
        StructuredOutput output = structured.orElseThrow();
        var schema = agent.outputSchema().orElseThrow();
        if (!schema.name().equals(output.schemaName()) || !message.requireTextOnly().equals(output.json())
                || !jsonSchemas.validateOutput(schema, output.json()).valid()) {
            throw new IllegalArgumentException("Frozen structured output is not the validated candidate");
        }
    }

    private static Map<String, Object> encodeFinalizationDecision(FinalizationDecision decision) {
        FinalizationDecision value = Objects.requireNonNull(decision, "Finalization gate returned null");
        return Map.of("outcome", value.outcome().name(), "reasonCode", value.reasonCode(), "explanation",
                value.explanation());
    }

    private static FinalizationDecision decodeFinalizationDecision(Map<String, Object> value) {
        Map<String, Object> source = AgentObservationCodec.exactMap(value, FINAL_DECISION_FIELDS, "finalizationDecision");
        try {
            return new FinalizationDecision(FinalizationDecision.Outcome.valueOf(AgentObservationCodec.text(source,
                            "outcome")), AgentObservationCodec.text(source, "reasonCode"),
                    AgentObservationCodec.text(source, "explanation"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid frozen finalization decision", invalid);
        }
    }

    private static AgentMessage finalizationFeedback(DurableAgentFrame frame, AgentLoopState candidate,
            FinalizationDecision decision) {
        String identity = frame.agentRunId() + '\n' + candidate.providerTurns() + '\n' + decision.reasonCode() + '\n'
                + decision.explanation();
        return AgentMessage
            .builder(MessageId.of("dfinal_" + DurableBindingIdentities.digest(identity).substring(0, 48)),
                    MessageRole.USER)
            .text(decision.explanation())
            .metadata(Map.of("runtime.input.kind", "finalization-continuation", "finalization.reason-code",
                    decision.reasonCode()))
            .build();
    }

    private Agent stepAgent(DurableStepEvidence evidence, RuntimeBinding runtime) {
        DurableAgentDeployment deployment = runtime.deployment();
        Agent agent = runtime.agent();
        Agent.Builder builder = Agent
            .builder()
            .id(agent.id())
            .version(agent.version())
            .instructions(agent.instructions())
            .model(evidence.selectedModel(deployment).model().model())
            .tools(evidence
                .tools()
                .stream()
                .map(tool -> tool.resolve(deployment).tool().tool())
                .toList())
            .modelOptions(evidence.modelOptions())
            .metadata(agent.metadata());
        agent.outputSchema().ifPresent(builder::outputSchema);
        return builder.build();
    }

    private DurableAgentFrame terminate(DurableAgentFrame frame, AgentLoopState state, AgentLoopState.Failure known) {
        return terminate(frame, state, known.termination(), known.reasonCode(), safeMessage(known));
    }

    private DurableAgentFrame terminate(DurableAgentFrame frame, AgentLoopState state, RunTermination termination,
            String reasonCode, String reason) {
        return frame.terminate(DurableAgentStateCodec.encode(state), termination, reasonCode, reason);
    }

    private static DurableEffectContext effectContext(DurableAgentFrame frame, String effectId, Instant deadline,
            Optional<String> preparedCallRef) {
        DurableEffectContext context = DurableEffectContext.capture(effectId, deadline, preparedCallRef);
        context.invocationAuthority().ifPresent(authority -> {
            if (!frame.agentRunId().equals(authority.runId())) {
                throw new IllegalArgumentException("Native invocation authority belongs to another Run");
            }
        });
        return context;
    }

    DurableAgentFrame interactionLimit(DurableAgentFrame frame) {
        return stopUnexecutedTool(frame, state(frame, resolve(frame).limits()), "interaction.limit",
                "Per-Turn Interaction limit reached before Wait creation");
    }

    DurableAgentFrame expireConfirmedNotExecuted(DurableAgentFrame frame) {
        if (!deadlineExpired(frame)) {
            throw new IllegalStateException("Confirmed non-execution has not reached its deadline");
        }
        AgentLoopState state = state(frame, resolve(frame).limits());
        if (state.phase() == AgentLoopState.Phase.TOOLS_PENDING) {
            return stopUnexecutedTool(frame, state, "budget.duration",
                    "Tool was confirmed not executed and the Run duration budget was exhausted");
        }
        return durationLimit(frame, state);
    }

    // Only for a selected call known not to have executed. An uncertain Effect must stay in recovery.
    private DurableAgentFrame stopUnexecutedTool(DurableAgentFrame frame, AgentLoopState state, String code,
            String reason) {
        if (!frame.toolBatchAdmitted() || frame.currentToolCall().isEmpty() || !frame.currentToolResult().isEmpty()) {
            throw new IllegalStateException("Expected a selected Tool without a result");
        }
        ToolCall call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        DurableAgentFrame staged = frame.stageToolMessage(AgentObservationCodec.encodeMessage(
                toolMessage(frame, call, ToolResult.terminalFailure(code, reason))));
        AgentLoopState closed = closeWithSkippedSuffix(staged, state,
                "Tool was not executed because an earlier tool ended the run");
        return terminate(staged, closed, RunTermination.LIMIT_REACHED, code, reason);
    }

    private AgentLoopState closeWithSkippedSuffix(DurableAgentFrame staged, AgentLoopState state, String reason) {
        List<ToolCall> calls = pendingCalls(state);
        List<AgentMessage> results = new ArrayList<>(calls.size());
        staged.stagedToolMessages().forEach(message -> results.add(AgentObservationCodec.decodeMessage(message)));
        for (int index = staged.toolIndex(); index < calls.size(); index++) {
            results.add(toolMessage(staged, calls.get(index), ToolResult.failure("TOOL_BATCH_SKIPPED", reason)));
        }
        return state.completeToolBatch(results);
    }

    private DurableAgentFrame durationLimit(DurableAgentFrame frame, AgentLoopState state) {
        return terminate(frame, state, RunTermination.LIMIT_REACHED, "budget.duration",
                "Run duration budget was exhausted before dispatch");
    }

    /** Pure refusal candidate: preserve observed usage/results, without admitting a new final or tool proposal. */
    DurableAgentFrame stopAdoption(DurableAgentFrame frame,String reasonCode) {
        if(frame.done())return frame;
        RuntimeBinding runtime=resolve(frame);
        AgentLoopState observed=state(frame,runtime.limits());
        if(!frame.providerResponse().isEmpty()) {
            var response=AgentObservationCodec.decodeResponse(frame.providerResponse(),"providerResponse");
            try {
                observed=AgentCausalReducer.reduce(stepAgent(step(frame),runtime),observed,response,runtime.limits(),runtime.jsonSchemas()).observedState();
            } catch (AgentLoopState.Failure known) {
                // The original observation already dictates this safe terminal outcome. Building an
                // unused STOP candidate must not turn an ordinary causal failure into uncertainty.
                return terminate(frame,observed,known);
            }
        }
        if (observed.phase() == AgentLoopState.Phase.TOOLS_PENDING) {
            if (!frame.currentToolResult().isEmpty()) {
                var call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
                var result = AgentObservationCodec.decodeToolResult(frame.currentToolResult());
                frame = frame.stageToolMessage(AgentObservationCodec.encodeMessage(toolMessage(frame, call, result)));
            }
            observed = closeWithSkippedSuffix(frame, observed,
                    "Tool was not executed because new execution adoption was refused");
        }
        return terminate(frame,observed,"budget.duration".equals(reasonCode)?RunTermination.LIMIT_REACHED:RunTermination.REJECTED,reasonCode,reasonCode);
    }

    private RuntimeBinding resolve(DurableAgentFrame frame) {
        DurableAgentFrame value = Objects.requireNonNull(frame, "frame");
        DurableAgentBindingDigest digest = new DurableAgentBindingDigest(value.bindingDigest());
        DurableAgentDeployment deployment = deployments
            .resolve(digest)
            .orElseThrow(() -> new IllegalStateException("Durable Agent binding is not available: " + digest.value()));
        DurableAgentBindingIdentity identity = DurableAgentBindingIdentity.create(deployment);
        if (!digest.value().equals(identity.digest())) {
            throw new IllegalStateException("Durable Agent deployment source returned a different binding");
        }
        if (value.invocationHistory() != null && deployment.session().isPresent()) {
            throw new IllegalStateException("Invocation history cannot also bind a Session projection writer");
        }
        RunLimits limits = AgentRunLimitsCodec.decode(value.runLimits());
        return new RuntimeBinding(deployment, deployment.agent(), limits, deployment.jsonSchemas());
    }

    private RuntimeBinding verifyEffect(DurableAgentFrame frame, String effectId) {
        RuntimeBinding runtime = resolve(frame);
        if (effectId == null || effectId.isBlank()) {
            throw new IllegalStateException("CompileFlow Effect id is missing");
        }
        return runtime;
    }

    private static AgentLoopState state(DurableAgentFrame frame, RunLimits limits) {
        return DurableAgentStateCodec.decode(frame.agentState(), limits);
    }

    private DurableStepEvidence step(DurableAgentFrame frame) {
        if (frame.currentStep().isEmpty()) {
            throw new IllegalStateException("Current Durable Step is missing");
        }
        return DurableStepEvidence.decode(frame.currentStep());
    }

    private ExactTool exactTool(DurableAgentFrame frame, RuntimeBinding runtime) {
        ToolCall call = AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        DurableStepEvidence.VisibleTool visible = step(frame)
            .findTool(call.toolName())
            .orElseThrow(() -> new IllegalStateException("Current Tool was not visible in this Step"));
        DurableToolBinding binding = visible.resolve(runtime.deployment());
        return new ExactTool(binding.tool().tool(), binding);
    }

    private ToolResolution resolveToolForBatch(DurableAgentFrame frame, ToolCall call, RuntimeBinding runtime) {
        if (frame.toolBatchTruncated()) {
            return new ToolResolution(null,
                    ToolResult.failure("TOOL_ARGUMENTS_TRUNCATED",
                            "Tool call was not executed because the provider response ended at its output limit; issue a complete call"));
        }
        DurableStepEvidence.VisibleTool visible = step(frame).findTool(call.toolName()).orElse(null);
        if (visible == null) {
            return new ToolResolution(null,
                    ToolResult.failure("TOOL_NOT_FOUND", "Tool was not visible in this exact Step: " + call.toolName()));
        }
        DurableToolBinding binding = visible.resolve(runtime.deployment());
        OfflineJsonSchemaValidator.Validation validation =
                runtime.jsonSchemas().validateToolArguments(binding.tool().tool().spec(), call.input());
        return validation.valid()
                ? new ToolResolution(binding, null)
                : new ToolResolution(null, ToolResult.failure("TOOL_ARGUMENTS_INVALID", validation.explanation()));
    }

    private int nextExecutableIndex(DurableAgentFrame frame, List<ToolCall> calls, RuntimeBinding runtime,
            int startIndex) {
        for (int index = startIndex; index < calls.size(); index++) {
            if (resolveToolForBatch(frame, calls.get(index), runtime).binding() != null) {
                return index;
            }
        }
        return calls.size();
    }

    private DurableAgentFrame advanceToolAdmission(DurableAgentFrame frame, List<ToolCall> calls, RuntimeBinding runtime,
            int admittedIndex) {
        int next = nextExecutableIndex(frame, calls, runtime, Math.addExact(admittedIndex, 1));
        return frame.advanceToolAdmission(next, next == calls.size());
    }

    private ToolAdmissionContext toolAdmissionContext(DurableAgentFrame frame, AgentLoopState state, ToolCall call,
            DurableToolBinding binding, RuntimeBinding runtime) {
        return new ToolAdmissionContext(RunId.of(frame.agentRunId()), turnId(frame.agentRunId(), state.providerTurns()), stepAgent(step(
                        frame), runtime), call, binding.tool().tool(), frame.requestContext(), deadline(frame), () -> deadlineExpired(
                frame));
    }

    private List<ToolResult> immediateResults(DurableAgentFrame frame, List<ToolCall> calls, RuntimeBinding runtime) {
        List<ToolResult> immediate = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            immediate.add(resolveToolForBatch(frame, call, runtime).immediateResult());
        }
        return immediate;
    }

    public DurableToolApprovalRequest approvalRequest(DurableAgentFrame frame, Instant expectedDeadline) {
        RuntimeBinding runtime = resolve(frame);
        AgentLoopState state = state(frame, runtime.limits());
        List<ToolCall> calls = pendingCalls(state);
        int index = frame.toolAdmissionIndex();
        if (frame.done() || state.phase() != AgentLoopState.Phase.TOOLS_PENDING || frame.toolBatchAdmitted()
                || frame.toolApprovalRequest().isEmpty() || index >= calls.size()) {
            throw new IllegalArgumentException("Approval evidence does not identify a pending Tool approval");
        }
        ToolCall call = calls.get(index);
        ToolResolution resolution = resolveToolForBatch(frame, call, runtime);
        if (resolution.binding() == null) {
            throw new IllegalArgumentException("Approval evidence does not identify an executable Tool");
        }
        validateApprovalRequest(frame, state, call, resolution.binding());
        Map<String, Object> request = frame.toolApprovalRequest();
        Instant expiresAt = Instant.parse(AgentObservationCodec.text(request, "deadline"));
        if (!expiresAt.equals(Objects.requireNonNull(expectedDeadline, "deadline"))) {
            throw new IllegalArgumentException("Approval deadline does not match the frozen request");
        }
        Tool tool = resolution.binding().tool().tool();
        return new DurableToolApprovalRequest(AgentObservationCodec.text(request, "approvalId"),
                RunId.of(frame.agentRunId()), turnId(frame.agentRunId(), state.providerTurns()), call, tool.spec(),
                tool.effectKind(), tool.timeout(), AgentObservationCodec.text(request, "approvalPolicy"), expiresAt);
    }

    private Map<String, Object> approvalRequest(DurableAgentFrame frame, AgentLoopState state, ToolCall call,
            DurableToolBinding binding, DurableToolAdmissionDecision decision) {
        Tool tool = binding.tool().tool();
        TurnId turn = turnId(frame.agentRunId(), state.providerTurns());
        String approvalId = approvalId(frame, turn, call, decision.approvalPolicy().orElseThrow());
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("approvalId", approvalId);
        request.put("runId", frame.agentRunId());
        request.put("turnId", turn.value());
        request.put("toolCall", AgentObservationCodec.encodeToolCall(call));
        request.put("toolDescription", tool.spec().description());
        request.put("effectKind", tool.effectKind().name());
        request.put("timeout", tool.timeout().toString());
        request.put("approvalPolicy", decision.approvalPolicy().orElseThrow());
        request.put("reasonCode", decision.reasonCode());
        request.put("explanation", decision.explanation());
        Instant businessDeadline =
                decision
            .approvalDeadline()
            .orElseGet(() -> clock.instant().plus(Duration.ofHours(24)));
        Instant effectiveDeadline = DurableScheduleTime.requireWaitDeadlineAt(
                earlier(businessDeadline, deadline(frame)).truncatedTo(ChronoUnit.MILLIS), "approvalDeadline");
        request.put("deadline", effectiveDeadline.toString());
        return Map.copyOf(request);
    }

    private void validateApprovalRequest(DurableAgentFrame frame, AgentLoopState state, ToolCall call,
            DurableToolBinding binding) {
        Map<String, Object> request =
                AgentObservationCodec.exactMap(frame.toolApprovalRequest(), APPROVAL_REQUEST_FIELDS, "toolApprovalRequest");
        Tool tool = binding.tool().tool();
        TurnId turn = turnId(frame.agentRunId(), state.providerTurns());
        String policy = ApiValues.requireText(AgentObservationCodec.text(request, "approvalPolicy"), "approvalPolicy", 256);
        ApiValues.requireText(AgentObservationCodec.text(request, "reasonCode"), "reasonCode", 128);
        ApiValues.requireText(AgentObservationCodec.text(request, "explanation"), "explanation", 2_048);
        boolean exact = approvalId(frame, turn, call, policy).equals(AgentObservationCodec.text(request, "approvalId"))
                && frame.agentRunId().equals(AgentObservationCodec.text(request, "runId"))
                && turn.value().equals(AgentObservationCodec.text(request, "turnId"))
                && AgentObservationCodec
                    .encodeToolCall(call)
                    .equals(AgentObservationCodec.map(request.get("toolCall"), "toolApprovalRequest.toolCall"))
                && tool.spec().description().equals(AgentObservationCodec.text(request, "toolDescription"))
                && tool.effectKind().name().equals(AgentObservationCodec.text(request, "effectKind"))
                && tool.timeout().toString().equals(AgentObservationCodec.text(request, "timeout"))
                && validApprovalDeadline(frame, AgentObservationCodec.text(request, "deadline"));
        if (!exact) {
            throw new IllegalArgumentException("Frozen approval request does not match the pending Tool call");
        }
    }

    private static boolean validApprovalDeadline(DurableAgentFrame frame, String value) {
        Instant frozen = Instant.parse(value);
        return frozen.equals(frozen.truncatedTo(ChronoUnit.MILLIS))
                && !frozen.isAfter(deadline(frame));
    }

    private static String approvalId(DurableAgentFrame frame, TurnId turn, ToolCall call, String policy) {
        return "approval_"
                + DurableBindingIdentities
                    .digest(
                            frame.bindingDigest() + '\n' + frame.agentRunId() + '\n' + turn.value() + '\n' + call
                                .id()
                                .value() + '\n' + policy)
                    .substring(0, 48);
    }

    private DurableAgentFrame admissionFailure(DurableAgentFrame frame, AgentLoopState state, List<ToolCall> calls,
            List<ToolResult> immediate, int failedIndex, RunTermination termination, String reasonCode, String reason) {
        List<AgentMessage> results = new ArrayList<>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            ToolResult result = immediate.get(index);
            if (result == null) {
                result = index == failedIndex
                        ? ToolResult.terminalFailure(reasonCode, reason)
                        : ToolResult.failure("TOOL_BATCH_SKIPPED",
                                "Tool was not executed because batch admission stopped");
            }
            results.add(toolMessage(frame, calls.get(index), result));
        }
        AgentLoopState closed = state.completeToolBatch(results);
        return frame.terminate(DurableAgentStateCodec.encode(closed), termination, reasonCode, reason);
    }

    private boolean priorWriteFailed(DurableAgentFrame frame, AgentLoopState state, RuntimeBinding runtime) {
        List<ToolCall> calls = pendingCalls(state);
        for (int index = 0; index < frame.stagedToolMessages().size(); index++) {
            AgentMessage result = AgentObservationCodec.decodeMessage(frame.stagedToolMessages().get(index));
            ToolResultFact fact = result.toolResult().orElseThrow();
            DurableStepEvidence.VisibleTool visible = step(frame).findTool(calls.get(index).toolName()).orElse(null);
            if (visible != null
                    && visible.resolve(runtime.deployment()).tool().tool().effectKind() == EffectKind.WRITE
                    && fact.outcome() != ToolResult.Outcome.SUCCEEDED) {
                return true;
            }
        }
        return false;
    }

    private ToolInvocation invocation(DurableAgentFrame frame, ToolCall call, RuntimeBinding runtime) {
        AgentLoopState state = state(frame, runtime.limits());
        return new ToolInvocation(RunId.of(frame.agentRunId()), turnId(frame.agentRunId(), state.providerTurns()),
                call.id(), call.toolName(), call.input(), frame.requestContext());
    }

    private ModelCallContext modelContext(DurableAgentFrame frame, AgentLoopState state, Instant effectDeadline) {
        return new ModelCallContext(RunId.of(frame.agentRunId()), turnId(frame.agentRunId(), state.providerTurns()),
                effectDeadline,
                () -> !clock.instant().isBefore(effectDeadline) || Thread.currentThread().isInterrupted(),
                Optional.empty(), resolve(frame).limits());
    }

    private List<ToolCall> pendingCalls(AgentLoopState state) {
        AgentMessage assistant = state.messages().get(state.messages().size() - 1);
        return assistant.toolCalls();
    }

    private AgentMessage toolMessage(DurableAgentFrame frame, ToolCall call, ToolResult result) {
        Map<String, String> metadata = new LinkedHashMap<>(result.metadata());
        ToolResultFact fact = ToolResultFact.from(call.toolName(), result);
        MessageId id =
                MessageId.of("dmsg_" + DurableBindingIdentities
                    .digest(frame.agentRunId() + '\n' + call.id().value() + "\nresult")
                    .substring(0, 48));
        return AgentMessage.tool(id, call.id(), result.payload(), fact, metadata);
    }

    private static TurnId turnId(String runId, int turn) {
        return TurnId.of("dturn_" + DurableBindingIdentities.digest(runId + '\n' + turn).substring(0, 48));
    }

    private static Instant deadline(DurableAgentFrame frame) {
        return frame.deadlineBound();
    }

    private boolean deadlineExpired(DurableAgentFrame frame) {
        return frame.deadlineExpired(clock.instant());
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.length() <= 2_048 ? message : message.substring(0, 2_048);
    }

    private record ExactTool(Tool tool, DurableToolBinding binding) {}

    private record ToolResolution(DurableToolBinding binding, ToolResult immediateResult) {}

    private record FrozenFinalCandidate(AgentLoopState state, Optional<StructuredOutput> structuredOutput) {}

    private record RuntimeBinding(DurableAgentDeployment deployment, Agent agent, RunLimits limits,
            OfflineJsonSchemaValidator jsonSchemas) {}
}
