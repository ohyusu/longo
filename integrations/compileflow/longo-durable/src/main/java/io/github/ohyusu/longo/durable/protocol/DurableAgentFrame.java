package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable internal Agent evidence. The Process carries only a content reference.
 *
 * @hidden Process-internal persisted frame
 */
public record DurableAgentFrame(
        @JsonProperty(required = true) int schemaVersion,
        @JsonProperty(required = true) String bindingDigest,
        @JsonProperty(required = true) Map<String, Object> agentState,
        @JsonProperty(required = true) String agentRunId,
        @JsonProperty(required = true) String deadline,
        @JsonProperty(required = true) Map<String, Object> runLimits,
        @JsonProperty(required = true) Map<String, String> requestContext,
        @JsonProperty(required = true) Map<String, Object> currentStep,
        @JsonProperty(required = true) Map<String, Object> providerResponse,
        @JsonProperty(required = true) Map<String, Object> finalizationCandidate,
        @JsonProperty(required = true) Map<String, Object> finalizationDecision,
        @JsonProperty(required = true) boolean toolBatchTruncated,
        @JsonProperty(required = true) boolean toolBatchAdmitted,
        @JsonProperty(required = true) int toolAdmissionIndex,
        @JsonProperty(required = true) Map<String, Object> toolApprovalRequest,
        @JsonProperty(required = true) int toolIndex,
        @JsonProperty(required = true) Map<String, Object> currentToolCall,
        @JsonProperty(required = true) Map<String, Object> currentToolResult,
        @JsonProperty(required = true) List<Map<String, Object>> stagedToolMessages,
        @JsonProperty(required = true) DurableAgentOutcome outcome,
        @JsonProperty(required = true) DurableAgentInvocationHistory.Descriptor invocationHistory,
        @JsonProperty(required = true) String acceptedAt,
        @JsonProperty(required = true) DurableAgentInteractions interactions) {
    /**
     * The only supported Process-frame schema. Every property is retained, including
     * explicit null values for invocation facts that do not apply to this Run.
     */
    public static final int SCHEMA_VERSION = 4;

    /**
     * Validates a serializer-safe closed frame.
     *
     * @param schemaVersion exact frame schema version
     * @param bindingDigest pinned deployment binding SHA-256
     * @param agentState portable causal reducer state
     * @param agentRunId stable Agent run identity
     * @param deadline absolute run deadline, or null for an unbounded Session invocation
     * @param runLimits immutable portable invocation limits
     * @param requestContext immutable request metadata
     * @param currentStep committed exact Step evidence, when materialized
     * @param providerResponse committed Provider response, when available
     * @param finalizationCandidate validated candidate and admitted candidate state, when staged
     * @param finalizationDecision committed closed Host decision, when available
     * @param toolBatchTruncated whether the admitted Tool batch came from an incomplete response
     * @param toolBatchAdmitted whether complete-batch admission committed the Tool dispatch permit
     * @param toolAdmissionIndex next Tool-call index awaiting bounded policy admission
     * @param toolApprovalRequest exact pending approval request, when suspended before dispatch
     * @param toolIndex next pending Tool-call index
     * @param currentToolCall selected Tool call, when prepared
     * @param currentToolResult proven Tool result, when available
     * @param stagedToolMessages complete results staged for atomic batch commit
     * @param outcome single active or terminal outcome authority
     * @param invocationHistory frozen initial history boundary; required for Session invocations
     * @param acceptedAt exact Session admission time, or null for a duration-bounded ordinary invocation
     * @param interactions retained Interaction reservations and current-Step prepared-call references
     */
    public DurableAgentFrame {
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported Durable Agent frame schema: " + schemaVersion);
        }
        Objects.requireNonNull(interactions, "interactions");
        bindingDigest = DurableBindingIdentities.requireDigest(bindingDigest, "bindingDigest");
        agentState = portableMap(agentState, "agentState");
        agentRunId = text(agentRunId, "agentRunId", 160);
        if (acceptedAt != null) {
            Instant admission = WireScalars.parseMicroInstant(acceptedAt);
            if (invocationHistory == null) {
                throw new IllegalArgumentException("Session frame requires its frozen history boundary");
            }
            if (deadline != null && !WireScalars.parseMicroInstant(deadline).isAfter(admission)) {
                throw new IllegalArgumentException("Session deadline must follow admission");
            }
        } else {
            deadline = text(deadline, "deadline", 64);
        }
        runLimits = portableMap(runLimits, "runLimits");
        AgentRunLimitsCodec.decode(runLimits);
        requestContext = ApiValues.immutableStringMap(requestContext, "requestContext");
        currentStep = portableMap(currentStep, "currentStep");
        providerResponse = portableMap(providerResponse, "providerResponse");
        finalizationCandidate = portableMap(finalizationCandidate, "finalizationCandidate");
        finalizationDecision = portableMap(finalizationDecision, "finalizationDecision");
        if (toolAdmissionIndex < 0) {
            throw new IllegalArgumentException("toolAdmissionIndex must be non-negative");
        }
        toolApprovalRequest = portableMap(toolApprovalRequest, "toolApprovalRequest");
        if (toolIndex < 0) {
            throw new IllegalArgumentException("toolIndex must be non-negative");
        }
        currentToolCall = portableMap(currentToolCall, "currentToolCall");
        currentToolResult = portableMap(currentToolResult, "currentToolResult");
        stagedToolMessages = portableMaps(stagedToolMessages, "stagedToolMessages");
        outcome = Objects.requireNonNull(outcome, "outcome");
        int pendingToolCount = pendingToolCount(agentState);
        if (toolAdmissionIndex > pendingToolCount) {
            throw new IllegalArgumentException("toolAdmissionIndex exceeds the pending Tool batch");
        }
        if (!toolApprovalRequest.isEmpty() && (toolBatchAdmitted || toolAdmissionIndex >= pendingToolCount)) {
            throw new IllegalArgumentException("A Tool approval request must identify one unadmitted pending call");
        }
        if (outcome.terminal()
                && (!currentStep.isEmpty() || !providerResponse.isEmpty() || !finalizationCandidate.isEmpty()
                || !finalizationDecision.isEmpty() || toolBatchTruncated || toolBatchAdmitted || toolAdmissionIndex != 0
                || !toolApprovalRequest.isEmpty() || toolIndex != 0 || !currentToolCall.isEmpty()
                || !currentToolResult.isEmpty() || !stagedToolMessages.isEmpty())) {
            throw new IllegalArgumentException("A terminal frame must not retain transient Step state");
        }
        if (toolBatchAdmitted && (!toolApprovalRequest.isEmpty() || toolAdmissionIndex != pendingToolCount)) {
            throw new IllegalArgumentException("An admitted Tool batch must have completed policy admission");
        }
    }

    /**
     * Returns an in-memory upper bound for APIs that require an Instant. MAX means
     * unbounded; it is never written as the Session deadline or used as its start time.
     * @return retained deadline or the unbounded comparison value
     */
    public Instant deadlineBound() {
        return deadline == null ? Instant.MAX : Instant.parse(deadline);
    }

    /**
     * @param now authoritative instant to compare with the retained deadline
     * @return true only if an explicit retained deadline has elapsed
     */
    public boolean deadlineExpired(Instant now) {
        return deadline != null && !Objects.requireNonNull(now, "now").isBefore(Instant.parse(deadline));
    }

    /**
     * @return exact Session admission instant, or the ordinary invocation's retained budget origin
     */
    public Instant budgetOrigin() {
        return acceptedAt != null
                ? Instant.parse(acceptedAt)
                : Instant.parse(deadline).minus(AgentRunLimitsCodec.decode(runLimits).maxDuration());
    }

    /**
     * Used by the generated while loop; outcome is the single authority.
     *
     * @return whether this frame carries a terminal outcome
     */
    public boolean done() {
        return outcome.terminal();
    }

    /**
     * Used by the generated Tool loop.
     *
     * @return whether another Tool call remains in the current batch
     */
    public boolean hasMoreTools() {
        return !done() && toolIndex < pendingToolCount();
    }

    /**
     * Replaces causal state.
     * @param state encoded causal state
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame withState(Map<String, Object> state) {
        return copy(state, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, toolBatchAdmitted, toolAdmissionIndex, toolApprovalRequest, toolIndex,
                currentToolCall, currentToolResult, stagedToolMessages, outcome);
    }

    /**
     * Starts a materialized Step.
     * @param step exact encoded Step evidence
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame withCurrentStep(Map<String, Object> step) {
        return copy(agentState, step, Map.of(), Map.of(), Map.of(), false, false, 0, Map.of(), 0, Map.of(), Map.of(),
                List.of(), outcome)
            .withInteractions(interactions.nextStep());
    }

    /**
     * Replaces retained Step evidence after compaction.
     * @param step exact encoded Step evidence
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame replaceCurrentStep(Map<String, Object> step) {
        return copy(agentState, step, providerResponse, finalizationCandidate, finalizationDecision, toolBatchTruncated,
                toolBatchAdmitted, toolAdmissionIndex, toolApprovalRequest, toolIndex, currentToolCall,
                currentToolResult, stagedToolMessages, outcome);
    }

    /**
     * Commits a Provider response.
     * @param response encoded response
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame withProviderResponse(Map<String, Object> response) {
        return copy(agentState, currentStep, response, Map.of(), Map.of(), false, false, 0, Map.of(), toolIndex,
                currentToolCall, currentToolResult, stagedToolMessages, outcome);
    }

    /**
     * Stages a finalization candidate.
     * @param observedState state after accepting the candidate
     * @param candidate encoded candidate
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame beginFinalization(Map<String, Object> observedState, Map<String, Object> candidate) {
        return copy(observedState, currentStep, Map.of(), candidate, Map.of(), false, false, 0, Map.of(), 0, Map.of(),
                Map.of(), List.of(), outcome);
    }

    /**
     * Commits a finalization decision.
     * @param decision encoded decision
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame withFinalizationDecision(Map<String, Object> decision) {
        return copy(agentState, currentStep, Map.of(), finalizationCandidate, decision, false, false, 0, Map.of(), 0,
                Map.of(), Map.of(), List.of(), outcome);
    }

    /**
     * Continues after a nonterminal finalization decision.
     * @param state next causal state
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame continueAfterFinalization(Map<String, Object> state) {
        return copy(state, Map.of(), Map.of(), Map.of(), Map.of(), false, false, 0, Map.of(), 0, Map.of(), Map.of(),
                List.of(), outcome);
    }

    /**
     * Starts Tool-batch processing.
     * @param state causal state carrying pending calls
     * @param truncated whether the Provider response ended incomplete
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame beginToolBatch(Map<String, Object> state, boolean truncated) {
        return copy(state, currentStep, Map.of(), Map.of(), Map.of(), truncated, false, 0, Map.of(), 0, Map.of(),
                Map.of(), List.of(), outcome);
    }

    /**
     * Positions bounded policy admission at the first executable call.
     * @param index first executable Tool-call index
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame beginToolAdmission(int index) {
        return copy(agentState, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, false, index, Map.of(), toolIndex, currentToolCall, currentToolResult,
                stagedToolMessages, outcome);
    }

    /**
     * Commits one accepted policy decision and selects the next executable call.
     * @param nextIndex next executable index, or the complete batch size
     * @param complete whether all executable calls have been admitted
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame advanceToolAdmission(int nextIndex, boolean complete) {
        return copy(agentState, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, complete, nextIndex, Map.of(), toolIndex, currentToolCall, currentToolResult,
                stagedToolMessages, outcome);
    }

    /**
     * Freezes one exact approval request before entering the Process Wait.
     * @param request portable exact-call approval request
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame awaitToolApproval(Map<String, Object> request) {
        if (!toolApprovalRequest.isEmpty()) {
            throw new IllegalStateException("A Tool approval request is already pending");
        }
        return copy(agentState, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, false, toolAdmissionIndex, request, toolIndex, currentToolCall, currentToolResult,
                stagedToolMessages, outcome);
    }

    /**
     * Commits the complete-batch dispatch permit without an external policy gate.
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame admitToolBatch() {
        int completeIndex = pendingToolCount();
        return copy(agentState, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, true, completeIndex, Map.of(), toolIndex, currentToolCall, currentToolResult,
                stagedToolMessages, outcome);
    }

    /**
     * Selects the next Tool call.
     * @param call encoded call
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame selectTool(Map<String, Object> call) {
        return copy(agentState, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, toolBatchAdmitted, toolAdmissionIndex, toolApprovalRequest, toolIndex, call,
                Map.of(), stagedToolMessages, outcome);
    }

    /**
     * Commits the current Tool result.
     * @param result encoded result
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame withToolResult(Map<String, Object> result) {
        return copy(agentState, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, toolBatchAdmitted, toolAdmissionIndex, toolApprovalRequest, toolIndex,
                currentToolCall, result, stagedToolMessages, outcome);
    }

    /**
     * Stages one Tool transcript message.
     * @param message encoded Tool message
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame stageToolMessage(Map<String, Object> message) {
        ArrayList<Map<String, Object>> staged = new ArrayList<>(stagedToolMessages);
        staged.add(message);
        return copy(agentState, currentStep, providerResponse, finalizationCandidate, finalizationDecision,
                toolBatchTruncated, toolBatchAdmitted, toolAdmissionIndex, toolApprovalRequest,
                Math.addExact(toolIndex, 1), Map.of(), Map.of(), List.copyOf(staged), outcome);
    }

    /**
     * Atomically closes a Tool batch.
     * @param state causal state with the complete batch appended
     * @return updated frame
     * @hidden Process transition
     */
    public DurableAgentFrame completeToolBatch(Map<String, Object> state) {
        return copy(state, Map.of(), Map.of(), Map.of(), Map.of(), false, false, 0, Map.of(), 0, Map.of(), Map.of(),
                List.of(), outcome);
    }

    /**
     * Completes without structured output.
     * @param state terminal causal state
     * @return terminal frame
     * @hidden Process transition
     */
    public DurableAgentFrame complete(Map<String, Object> state) {
        return complete(state, Optional.empty());
    }

    /**
     * Completes with an optional structured result.
     * @param state terminal causal state
     * @param structuredOutput validated structured output
     * @return terminal frame
     * @hidden Process transition
     */
    public DurableAgentFrame complete(Map<String, Object> state, Optional<StructuredOutput> structuredOutput) {
        return copy(state, Map.of(), Map.of(), Map.of(), Map.of(), false, false, 0, Map.of(), 0, Map.of(), Map.of(),
                List.of(), DurableAgentOutcome.completed(structuredOutput));
    }

    /**
     * Terminates with a closed non-success outcome.
     * @param state terminal causal state
     * @param termination closed termination class
     * @param reasonCode stable reason code
     * @param reason bounded explanation
     * @return terminal frame
     * @hidden Process transition
     */
    public DurableAgentFrame terminate(Map<String, Object> state, RunTermination termination, String reasonCode,
            String reason) {
        if (termination == RunTermination.COMPLETED) {
            throw new IllegalArgumentException("Known failure termination cannot be COMPLETED");
        }
        return copy(state, Map.of(), Map.of(), Map.of(), Map.of(), false, false, 0, Map.of(), 0, Map.of(), Map.of(),
                List.of(), DurableAgentOutcome.terminal(termination, reasonCode, reason));
    }

    private DurableAgentFrame copy(Map<String, Object> state, Map<String, Object> step, Map<String, Object> response,
            Map<String, Object> candidate, Map<String, Object> decision, boolean truncated, boolean admitted,
            int nextAdmissionIndex, Map<String, Object> approvalRequest, int nextToolIndex, Map<String, Object> call,
            Map<String, Object> result, List<Map<String, Object>> staged, DurableAgentOutcome nextOutcome) {
        return new DurableAgentFrame(SCHEMA_VERSION, bindingDigest, state, agentRunId, deadline, runLimits,
                requestContext, step, response, candidate, decision, truncated, admitted, nextAdmissionIndex,
                approvalRequest, nextToolIndex, call, result, staged, nextOutcome, invocationHistory, acceptedAt,
                interactions);
    }

    /**
     * @return consumed Interaction slots for this invocation/Session Turn.
     */
    public int interactionCreatedCount() {
        return interactions.createdCount();
    }

    /**
     * Reserves one slot in the frame that is persisted before issuing a new Wait.
     *
     * @return updated frame with one additional reservation; the caller must retain it before creating the Wait
     */
    public DurableAgentFrame reserveInteraction() {
        return withInteractions(interactions.reserve());
    }

    /**
     * Retains the exact material for one source call in the current Step.
     *
     * @param callId original source Tool-call identity within the current Step
     * @param reference digest of the exact retained PreparedCall material
     * @return frame carrying the prepared reference under its existing Interaction reservation
     * @throws IllegalStateException if no Interaction reservation exists
     */
    public DurableAgentFrame withPreparedCall(String callId, String reference) {
        if (interactions.createdCount() == 0) {
            throw new IllegalStateException("Preparation requires a reserved Interaction");
        }
        return withInteractions(interactions.prepared(callId, reference));
    }

    public Optional<String> preparedCall(String callId) {
        return Optional.ofNullable(interactions.preparedCalls().get(callId));
    }

    private DurableAgentFrame withInteractions(DurableAgentInteractions value) {
        return new DurableAgentFrame(SCHEMA_VERSION, bindingDigest,
                agentState, agentRunId, deadline, runLimits, requestContext, currentStep, providerResponse,
                finalizationCandidate, finalizationDecision, toolBatchTruncated, toolBatchAdmitted, toolAdmissionIndex,
                toolApprovalRequest, toolIndex, currentToolCall, currentToolResult, stagedToolMessages, outcome,
                invocationHistory, acceptedAt, value);
    }

    private int pendingToolCount() {
        return pendingToolCount(agentState);
    }

    private static int pendingToolCount(Map<String, Object> state) {
        Object messages = state.get("messages");
        if (!(messages instanceof List<?> values) || values.isEmpty()) {
            return 0;
        }
        Object tail = values.get(values.size() - 1);
        if (!(tail instanceof Map<?, ?> message)) {
            return 0;
        }
        Object calls = message.get("toolCalls");
        return calls instanceof List<?> list ? list.size() : 0;
    }

    private static Map<String, Object> portableMap(Map<String, Object> value, String name) {
        return DurableEvidenceValues.freeze(Objects.requireNonNull(value, name));
    }

    private static List<Map<String, Object>> portableMaps(List<Map<String, Object>> values, String name) {
        List<Map<String, Object>> source = Objects.requireNonNull(values, name);
        ArrayList<Map<String, Object>> frozen = new ArrayList<>(source.size());
        for (int index = 0; index < source.size(); index++) {
            frozen.add(portableMap(source.get(index), name + '[' + index + ']'));
        }
        return List.copyOf(frozen);
    }

    private static String text(String value, String name, int maximum) {
        String checked = Objects.requireNonNull(value, name);
        if (checked.isBlank() || checked.length() > maximum) {
            throw new IllegalArgumentException(name + " must be non-blank and bounded");
        }
        return checked;
    }
}
