package com.alibaba.compileflow.agent.api.internal;

import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic, portable state of the provider/tool loop.
 *
 * <p>The state owns only replayable facts. Clocks, cancellation, event
 * delivery, Provider and Tool I/O, policy evaluation, and Session commits are
 * host concerns and deliberately remain outside this reducer.</p>
 *
 * <p>This type is public only for sibling runtime artifacts. Applications must
 * not treat it as an extension point.</p>
 */
public final class AgentLoopState {

    /** The next deterministic transition allowed by the loop. */
    public enum Phase {
        READY_FOR_PROVIDER,
        PROVIDER_PENDING,
        TOOLS_PENDING,
        FINAL_PENDING,
        COMPLETED
    }

    private final List<AgentMessage> messages;
    private final ModelUsage usage;
    private final int providerTurns;
    private final int toolCalls;
    private final int externalWrites;
    private final int approvalRequests;
    private final long outputCharacters;
    private final Phase phase;
    private final Set<MessageId> messageIds;
    private final Set<ToolCallId> toolCallIds;
    private final List<ToolCallId> pendingToolCallIds;

    private AgentLoopState(
            List<AgentMessage> messages,
            ModelUsage usage,
            int providerTurns,
            int toolCalls,
            int externalWrites,
            int approvalRequests,
            long outputCharacters,
            Phase phase,
            Set<MessageId> messageIds,
            Set<ToolCallId> toolCallIds,
            List<ToolCallId> pendingToolCallIds) {
        this.messages = messages;
        this.usage = usage;
        this.providerTurns = providerTurns;
        this.toolCalls = toolCalls;
        this.externalWrites = externalWrites;
        this.approvalRequests = approvalRequests;
        this.outputCharacters = outputCharacters;
        this.phase = phase;
        this.messageIds = messageIds;
        this.toolCallIds = toolCallIds;
        this.pendingToolCallIds = pendingToolCallIds;
    }

    /** Starts a run from one complete persisted transcript. */
    public static AgentLoopState start(List<AgentMessage> messages) {
        List<AgentMessage> immutableMessages = List.copyOf(messages);
        AgentTranscript.Identity identity;
        try {
            identity = AgentTranscript.persisted(immutableMessages);
        } catch (IllegalArgumentException invalid) {
            throw failure(
                    RunTermination.CONTEXT_FAILURE,
                    "context.transcript-invalid",
                    invalid.getMessage());
        }
        return new AgentLoopState(
                immutableMessages,
                ModelUsage.zero(),
                0,
                0,
                0,
                0,
                0,
                Phase.READY_FOR_PROVIDER,
                identity.messageIds(),
                identity.toolCallIds(),
                List.of());
    }

    /**
     * Reconstructs and validates a state loaded from a durable data boundary.
     * Derived identity sets and pending calls are never trusted from storage.
     */
    public static AgentLoopState restore(
            List<AgentMessage> messages,
            ModelUsage usage,
            int providerTurns,
            int toolCalls,
            int externalWrites,
            int approvalRequests,
            long outputCharacters,
            Phase phase) {
        List<AgentMessage> immutableMessages = List.copyOf(messages);
        ModelUsage validatedUsage = Objects.requireNonNull(usage, "usage");
        Phase validatedPhase = Objects.requireNonNull(phase, "phase");
        if (providerTurns < 0 || toolCalls < 0 || externalWrites < 0
                || approvalRequests < 0 || outputCharacters < 0) {
            throw new IllegalArgumentException(
                    "Agent loop counters must be non-negative");
        }
        if (externalWrites > toolCalls || approvalRequests > toolCalls) {
            throw new IllegalArgumentException(
                    "Write and approval counts cannot exceed tool calls");
        }
        if (validatedPhase != Phase.READY_FOR_PROVIDER
                && providerTurns == 0) {
            throw new IllegalArgumentException(
                    validatedPhase + " requires at least one Provider turn");
        }
        AgentTranscript.State transcript = AgentTranscript.inFlight(
                immutableMessages);
        List<ToolCallId> pending = transcript.pendingToolCallIds();
        if (validatedPhase == Phase.TOOLS_PENDING) {
            if (pending.isEmpty()) {
                throw new IllegalArgumentException(
                        "TOOLS_PENDING requires an unresolved ToolCall batch");
            }
        } else if (!pending.isEmpty()) {
            throw new IllegalArgumentException(
                    validatedPhase + " cannot contain unresolved ToolCalls");
        }
        if (validatedPhase == Phase.FINAL_PENDING
                || validatedPhase == Phase.COMPLETED) {
            AgentMessage tail = immutableMessages.get(
                    immutableMessages.size() - 1);
            if (tail.role() != MessageRole.ASSISTANT
                    || !tail.toolCalls().isEmpty()) {
                throw new IllegalArgumentException(
                        validatedPhase + " requires a final assistant message");
            }
        }
        return new AgentLoopState(
                immutableMessages,
                validatedUsage,
                providerTurns,
                toolCalls,
                externalWrites,
                approvalRequests,
                outputCharacters,
                validatedPhase,
                transcript.identity().messageIds(),
                transcript.identity().toolCallIds(),
                pending);
    }

    /** Adds accepted USER inputs at a safe provider boundary. */
    public AgentLoopState appendInputs(List<AgentMessage> inputs) {
        requirePhase(Phase.READY_FOR_PROVIDER);
        if (inputs.isEmpty()) {
            return this;
        }
        return appendClosedInputs(inputs, Phase.READY_FOR_PROVIDER);
    }

    /** Reserves the next provider occurrence. */
    public AgentLoopState beginProviderTurn(RunBudget budget) {
        requirePhase(Phase.READY_FOR_PROVIDER);
        int next;
        try {
            next = Math.addExact(providerTurns, 1);
        } catch (ArithmeticException overflow) {
            throw budgetFailure(
                    "budget.provider-turns",
                    "Provider turn budget was exhausted");
        }
        if (next > budget.maxProviderTurns()) {
            throw budgetFailure(
                    "budget.provider-turns",
                    "Provider turn budget was exhausted");
        }
        return copy(
                usage,
                next,
                toolCalls,
                externalWrites,
                approvalRequests,
                outputCharacters,
                Phase.PROVIDER_PENDING,
                messages,
                messageIds,
                toolCallIds,
                pendingToolCallIds);
    }

    /**
     * Accounts one exact Provider response before it is admitted to history.
     * This split preserves response usage when cancellation wins immediately
     * after the Provider boundary without admitting new work.
     */
    public RecordedResponse recordProviderResponse(ModelResponse response) {
        requirePhase(Phase.PROVIDER_PENDING);
        ModelResponse validated = validateProviderResponse(response);
        ModelUsage cumulative;
        try {
            cumulative = usage.plus(validated.usage());
        } catch (ArithmeticException overflow) {
            throw budgetFailure(
                    "budget.usage-overflow",
                    "Cumulative model usage exceeded the runtime range");
        }
        AgentLoopState usageAccounted = copy(
                cumulative,
                providerTurns,
                toolCalls,
                externalWrites,
                approvalRequests,
                outputCharacters,
                Phase.PROVIDER_PENDING,
                messages,
                messageIds,
                toolCallIds,
                pendingToolCallIds);
        return new RecordedResponse(usageAccounted, validated);
    }

    /** Atomically applies the full deterministic Provider-response reduction. */
    public AgentLoopState acceptProviderResponse(
            ModelResponse response, RunBudget budget) {
        RecordedResponse recorded = recordProviderResponse(response);
        AccountedResponse accounted = recorded.accountOutput(budget);
        accounted.enforceBudget(budget);
        return accounted.admit();
    }

    /** Validates the structural Provider response boundary. */
    public static ModelResponse validateProviderResponse(
            ModelResponse response) {
        ModelResponse validated = Objects.requireNonNull(response, "response");
        if (validated.message().role() != MessageRole.ASSISTANT) {
            throw failure(
                    RunTermination.MODEL_FAILURE,
                    "model.invalid-message-role",
                    "Model response message must have ASSISTANT role");
        }
        return validated;
    }

    /** Reserves every ToolCall in the currently pending ordered batch. */
    public AgentLoopState reserveToolCalls(RunBudget budget) {
        requirePhase(Phase.TOOLS_PENDING);
        long next = (long) toolCalls + pendingToolCallIds.size();
        if (next > budget.maxToolCalls()) {
            throw budgetFailure(
                    "budget.tool-calls",
                    "Tool call budget was exhausted");
        }
        return withCounts((int) next, externalWrites, approvalRequests);
    }

    /** Reserves WRITE effects discovered by complete structural preflight. */
    public AgentLoopState reserveExternalWrites(
            int count, RunBudget budget) {
        requirePhase(Phase.TOOLS_PENDING);
        int validated = nonNegative(count, "count");
        long next = (long) externalWrites + validated;
        if (next > budget.maxExternalWrites()) {
            throw budgetFailure(
                    "budget.external-writes",
                    "External write budget was exhausted");
        }
        return withCounts(toolCalls, (int) next, approvalRequests);
    }

    /** Checks an entire approval batch before any request is dispatched. */
    public void requireApprovalCapacity(int count, RunBudget budget) {
        requirePhase(Phase.TOOLS_PENDING);
        int validated = nonNegative(count, "count");
        if ((long) approvalRequests + validated
                > budget.maxApprovalRequests()) {
            throw budgetFailure(
                    "budget.approval-requests",
                    "Approval request budget was exhausted");
        }
    }

    /** Records exactly one approval request immediately before dispatch. */
    public AgentLoopState recordApprovalRequest(RunBudget budget) {
        requirePhase(Phase.TOOLS_PENDING);
        int next;
        try {
            next = Math.addExact(approvalRequests, 1);
        } catch (ArithmeticException overflow) {
            throw budgetFailure(
                    "budget.approval-requests",
                    "Approval request budget was exhausted");
        }
        if (next > budget.maxApprovalRequests()) {
            throw budgetFailure(
                    "budget.approval-requests",
                    "Approval request budget was exhausted");
        }
        return withCounts(toolCalls, externalWrites, next);
    }

    /** Closes the exact pending ToolCall batch in Provider order. */
    public AgentLoopState completeToolBatch(List<AgentMessage> results) {
        requirePhase(Phase.TOOLS_PENDING);
        List<AgentMessage> validated = List.copyOf(results);
        if (validated.size() != pendingToolCallIds.size()) {
            throw failure(
                    RunTermination.INTERNAL_FAILURE,
                    "runtime.invalid-tool-batch",
                    "Tool result batch does not close every pending call");
        }
        Set<MessageId> nextMessageIds = new HashSet<>(messageIds);
        for (int index = 0; index < validated.size(); index++) {
            AgentMessage result = validated.get(index);
            ToolCallId expected = pendingToolCallIds.get(index);
            if (result.role() != MessageRole.TOOL
                    || result.inResponseTo().isEmpty()
                    || !result.inResponseTo().orElseThrow().equals(expected)) {
                throw failure(
                        RunTermination.INTERNAL_FAILURE,
                        "runtime.invalid-tool-batch",
                        "Tool result batch is not in Provider call order");
            }
            if (!nextMessageIds.add(result.id())) {
                throw failure(
                        RunTermination.INTERNAL_FAILURE,
                        "runtime.duplicate-message-id",
                        "Message ID was reused in one run: "
                                + result.id().value());
            }
        }
        List<AgentMessage> nextMessages = append(messages, validated);
        try {
            AgentTranscript.persisted(nextMessages);
        } catch (IllegalArgumentException invalid) {
            throw failure(
                    RunTermination.INTERNAL_FAILURE,
                    "runtime.invalid-tool-batch",
                    invalid.getMessage());
        }
        return copy(
                usage,
                providerTurns,
                toolCalls,
                externalWrites,
                approvalRequests,
                outputCharacters,
                Phase.READY_FOR_PROVIDER,
                nextMessages,
                Set.copyOf(nextMessageIds),
                toolCallIds,
                List.of());
    }

    /** Adds a steering/follow-up boundary after a candidate final answer. */
    public AgentLoopState continueAfterFinal(List<AgentMessage> inputs) {
        requirePhase(Phase.FINAL_PENDING);
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("inputs must not be empty");
        }
        return appendClosedInputs(inputs, Phase.READY_FOR_PROVIDER);
    }

    /** Seals a final response after guardrails and the control boundary. */
    public AgentLoopState complete() {
        requirePhase(Phase.FINAL_PENDING);
        return copy(
                usage,
                providerTurns,
                toolCalls,
                externalWrites,
                approvalRequests,
                outputCharacters,
                Phase.COMPLETED,
                messages,
                messageIds,
                toolCallIds,
                pendingToolCallIds);
    }

    /** Revalidates all reserved work and observed usage against the Agent budget. */
    public void enforceBudget(RunBudget budget) {
        enforceRestorableBudget(budget);
        AgentModelBudget.enforceUsage(
                budget, usage, outputCharacters);
    }

    /**
     * Revalidates persisted bounds that can never legitimately be exceeded.
     *
     * <p>A terminal state may retain Provider-reported token or cost usage
     * beyond its limit because that fact is only known after dispatch. Work
     * reservations and output characters are bounded before the corresponding
     * state is created and therefore may never exceed their limits.</p>
     */
    public void enforceRestorableBudget(RunBudget budget) {
        Objects.requireNonNull(budget, "budget");
        if (providerTurns > budget.maxProviderTurns()) {
            throw budgetFailure(
                    "budget.provider-turns",
                    "Provider turn budget was exhausted");
        }
        if (toolCalls > budget.maxToolCalls()) {
            throw budgetFailure(
                    "budget.tool-calls",
                    "Tool call budget was exhausted");
        }
        if (externalWrites > budget.maxExternalWrites()) {
            throw budgetFailure(
                    "budget.external-writes",
                    "External write budget was exhausted");
        }
        if (approvalRequests > budget.maxApprovalRequests()) {
            throw budgetFailure(
                    "budget.approval-requests",
                    "Approval request budget was exhausted");
        }
        if (outputCharacters > budget.maxOutputCharacters()) {
            throw budgetFailure(
                    "budget.output-characters",
                    "Model output character budget was exhausted");
        }
    }

    public List<AgentMessage> messages() {
        return messages;
    }

    public ModelUsage usage() {
        return usage;
    }

    public int providerTurns() {
        return providerTurns;
    }

    public int toolCalls() {
        return toolCalls;
    }

    public int externalWrites() {
        return externalWrites;
    }

    public int approvalRequests() {
        return approvalRequests;
    }

    public long outputCharacters() {
        return outputCharacters;
    }

    public Phase phase() {
        return phase;
    }

    public List<ToolCallId> pendingToolCallIds() {
        return pendingToolCallIds;
    }

    private AgentLoopState appendClosedInputs(
            List<AgentMessage> inputs, Phase nextPhase) {
        List<AgentMessage> validated = List.copyOf(inputs);
        Set<MessageId> nextMessageIds = new HashSet<>(messageIds);
        for (AgentMessage input : validated) {
            if (input.role() != MessageRole.USER) {
                throw failure(
                        RunTermination.CONTEXT_FAILURE,
                        "context.transcript-invalid",
                        "Runtime boundary inputs must have USER role");
            }
            if (!nextMessageIds.add(input.id())) {
                throw failure(
                        RunTermination.CONTEXT_FAILURE,
                        "context.duplicate-message-id",
                        "Message ID was reused in one run: "
                                + input.id().value());
            }
        }
        List<AgentMessage> nextMessages = append(messages, validated);
        try {
            AgentTranscript.persisted(nextMessages);
        } catch (IllegalArgumentException invalid) {
            throw failure(
                    RunTermination.CONTEXT_FAILURE,
                    "context.transcript-invalid",
                    invalid.getMessage());
        }
        return copy(
                usage,
                providerTurns,
                toolCalls,
                externalWrites,
                approvalRequests,
                outputCharacters,
                nextPhase,
                nextMessages,
                Set.copyOf(nextMessageIds),
                toolCallIds,
                List.of());
    }

    private AgentLoopState admit(ModelResponse response) {
        Set<MessageId> nextMessageIds = new HashSet<>(messageIds);
        AgentMessage message = response.message();
        if (!nextMessageIds.add(message.id())) {
            throw failure(
                    RunTermination.MODEL_FAILURE,
                    "model.duplicate-message-id",
                    "Message ID was reused in one run: "
                            + message.id().value());
        }
        Set<ToolCallId> nextToolCallIds = new HashSet<>(toolCallIds);
        List<ToolCallId> pending = new ArrayList<>(
                message.toolCalls().size());
        for (ToolCall call : message.toolCalls()) {
            if (!nextToolCallIds.add(call.id())) {
                throw failure(
                        RunTermination.MODEL_FAILURE,
                        "model.duplicate-tool-call-id",
                        "Provider reused tool call ID: "
                                + call.id().value());
            }
            pending.add(call.id());
        }
        List<AgentMessage> nextMessages = append(
                messages, List.of(message));
        return copy(
                usage,
                providerTurns,
                toolCalls,
                externalWrites,
                approvalRequests,
                outputCharacters,
                pending.isEmpty()
                        ? Phase.FINAL_PENDING
                        : Phase.TOOLS_PENDING,
                nextMessages,
                Set.copyOf(nextMessageIds),
                Set.copyOf(nextToolCallIds),
                List.copyOf(pending));
    }

    private AgentLoopState withCounts(
            int nextToolCalls,
            int nextExternalWrites,
            int nextApprovalRequests) {
        return copy(
                usage,
                providerTurns,
                nextToolCalls,
                nextExternalWrites,
                nextApprovalRequests,
                outputCharacters,
                phase,
                messages,
                messageIds,
                toolCallIds,
                pendingToolCallIds);
    }

    private AgentLoopState copy(
            ModelUsage nextUsage,
            int nextProviderTurns,
            int nextToolCalls,
            int nextExternalWrites,
            int nextApprovalRequests,
            long nextOutputCharacters,
            Phase nextPhase,
            List<AgentMessage> nextMessages,
            Set<MessageId> nextMessageIds,
            Set<ToolCallId> nextToolCallIds,
            List<ToolCallId> nextPendingToolCallIds) {
        return new AgentLoopState(
                nextMessages,
                nextUsage,
                nextProviderTurns,
                nextToolCalls,
                nextExternalWrites,
                nextApprovalRequests,
                nextOutputCharacters,
                nextPhase,
                nextMessageIds,
                nextToolCallIds,
                nextPendingToolCallIds);
    }

    private void requirePhase(Phase expected) {
        if (phase != expected) {
            throw new IllegalStateException(
                    "Expected Agent loop phase " + expected + " but was " + phase);
        }
    }

    private static int nonNegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must be non-negative");
        }
        return value;
    }

    private static List<AgentMessage> append(
            List<AgentMessage> existing, List<AgentMessage> added) {
        List<AgentMessage> result = new ArrayList<>(
                existing.size() + added.size());
        result.addAll(existing);
        result.addAll(added);
        return List.copyOf(result);
    }

    private static Failure budgetFailure(
            String reasonCode, String message) {
        return failure(
                RunTermination.BUDGET_EXHAUSTED, reasonCode, message);
    }

    private static Failure failure(
            RunTermination termination,
            String reasonCode,
            String message) {
        return new Failure(termination, reasonCode, message);
    }

    /** Accounted response whose admission remains an explicit safe boundary. */
    public static final class RecordedResponse {

        private final AgentLoopState usageAccounted;
        private final ModelResponse response;

        private RecordedResponse(
                AgentLoopState usageAccounted, ModelResponse response) {
            this.usageAccounted = usageAccounted;
            this.response = response;
        }

        public AgentLoopState usageAccounted() {
            return usageAccounted;
        }

        /** Accounts the exact bounded Provider response payload. */
        public AccountedResponse accountOutput(RunBudget budget) {
            long characters = AgentModelBudget.reserveOutput(
                    usageAccounted.outputCharacters, response, budget);
            AgentLoopState state = usageAccounted.copy(
                    usageAccounted.usage,
                    usageAccounted.providerTurns,
                    usageAccounted.toolCalls,
                    usageAccounted.externalWrites,
                    usageAccounted.approvalRequests,
                    characters,
                    Phase.PROVIDER_PENDING,
                    usageAccounted.messages,
                    usageAccounted.messageIds,
                    usageAccounted.toolCallIds,
                    usageAccounted.pendingToolCallIds);
            return new AccountedResponse(state, response);
        }
    }

    /** Provider response with usage and exact output payload already counted. */
    public static final class AccountedResponse {

        private final AgentLoopState state;
        private final ModelResponse response;

        private AccountedResponse(
                AgentLoopState state, ModelResponse response) {
            this.state = state;
            this.response = response;
        }

        public AgentLoopState state() {
            return state;
        }

        public void enforceBudget(RunBudget budget) {
            AgentModelBudget.enforceUsage(
                    budget, state.usage, state.outputCharacters);
        }

        public AgentLoopState admit() {
            return state.admit(response);
        }
    }

    /** Classified deterministic transition failure. */
    public static final class Failure extends RuntimeException {

        private final RunTermination termination;
        private final String reasonCode;

        Failure(
                RunTermination termination,
                String reasonCode,
                String message) {
            super(message);
            this.termination = Objects.requireNonNull(
                    termination, "termination");
            this.reasonCode = Objects.requireNonNull(
                    reasonCode, "reasonCode");
        }

        public RunTermination termination() {
            return termination;
        }

        public String reasonCode() {
            return reasonCode;
        }
    }
}
