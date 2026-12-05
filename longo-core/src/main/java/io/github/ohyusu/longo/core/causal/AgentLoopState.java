package io.github.ohyusu.longo.core.causal;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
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
 *
 * <p>The current phase graph encodes the sequential, closed-batch reference
 * interpreter. Stable identity, no-orphan, bound and authority invariants are
 * constitutional; future certified interpreters are not required to reuse
 * this exact phase representation.</p>
 */
public final class AgentLoopState {
    /**
     * The next deterministic transition allowed by the loop.
     */
    public enum Phase {
        /**
         * The transcript is closed and the next Provider turn may begin.
         */
        READY_FOR_PROVIDER,
        /**
         * One Provider request has been reserved and awaits its response.
         */
        PROVIDER_PENDING,
        /**
         * An admitted ToolCall batch awaits its ordered results.
         */
        TOOLS_PENDING,
        /**
         * An admitted final candidate awaits Host control linearization.
         */
        FINAL_PENDING,
        /**
         * The final response is sealed.
         */
        COMPLETED
    }

    private final List<AgentMessage> messages;
    private final ModelUsage usage;
    private final int providerTurns;
    private final int toolCalls;
    private final long outputCharacters;
    private final Phase phase;
    private final Set<MessageId> messageIds;
    private final Set<ToolCallId> toolCallIds;
    private final List<ToolCallId> pendingToolCallIds;

    private AgentLoopState(List<AgentMessage> messages, ModelUsage usage, int providerTurns, int toolCalls,
            long outputCharacters, Phase phase, Set<MessageId> messageIds, Set<ToolCallId> toolCallIds,
            List<ToolCallId> pendingToolCallIds) {
        this.messages = messages;
        this.usage = usage;
        this.providerTurns = providerTurns;
        this.toolCalls = toolCalls;
        this.outputCharacters = outputCharacters;
        this.phase = phase;
        this.messageIds = messageIds;
        this.toolCallIds = toolCallIds;
        this.pendingToolCallIds = pendingToolCallIds;
    }

    /**
     * Starts a run from one complete persisted transcript.
     *
     * @param messages complete persisted transcript
     * @return the validated initial loop state
     */
    public static AgentLoopState start(List<AgentMessage> messages) {
        List<AgentMessage> immutableMessages = List.copyOf(messages);
        AgentTranscript.Identity identity;
        try {
            identity = AgentTranscript.persisted(immutableMessages);
        } catch (IllegalArgumentException invalid) {
            throw failure(RunTermination.HOST_FAILURE, "runtime.transcript-invalid", invalid.getMessage());
        }
        return new AgentLoopState(immutableMessages, ModelUsage.zero(), 0, 0, 0, Phase.READY_FOR_PROVIDER,
                identity.messageIds(), identity.toolCallIds(), List.of());
    }

    /**
     * Reconstructs and validates a state loaded from a durable data boundary.
     * Derived identity sets and pending calls are never trusted from storage.
     *
     * @param messages persisted or in-flight transcript
     * @param usage cumulative observed model usage
     * @param providerTurns reserved Provider turn count
     * @param toolCalls reserved Tool call count
     * @param outputCharacters exact observed output character count
     * @param phase persisted loop phase
     * @return the validated reconstructed state
     */
    public static AgentLoopState restore(List<AgentMessage> messages, ModelUsage usage, int providerTurns, int toolCalls,
            long outputCharacters, Phase phase) {
        List<AgentMessage> immutableMessages = List.copyOf(messages);
        ModelUsage validatedUsage = Objects.requireNonNull(usage, "usage");
        Phase validatedPhase = Objects.requireNonNull(phase, "phase");
        if (providerTurns < 0 || toolCalls < 0 || outputCharacters < 0) {
            throw new IllegalArgumentException("Agent loop counters must be non-negative");
        }
        if (validatedPhase != Phase.READY_FOR_PROVIDER && providerTurns == 0) {
            throw new IllegalArgumentException(validatedPhase + " requires at least one Provider turn");
        }
        AgentTranscript.State transcript = AgentTranscript.inFlight(immutableMessages);
        List<ToolCallId> pending = transcript.pendingToolCallIds();
        if (validatedPhase == Phase.TOOLS_PENDING) {
            if (pending.isEmpty()) {
                throw new IllegalArgumentException("TOOLS_PENDING requires an unresolved ToolCall batch");
            }
        } else if (!pending.isEmpty()) {
            throw new IllegalArgumentException(validatedPhase + " cannot contain unresolved ToolCalls");
        }
        if (validatedPhase == Phase.FINAL_PENDING || validatedPhase == Phase.COMPLETED) {
            AgentMessage tail = immutableMessages.get(immutableMessages.size() - 1);
            if (tail.role() != MessageRole.ASSISTANT || !tail.toolCalls().isEmpty()) {
                throw new IllegalArgumentException(validatedPhase + " requires a final assistant message");
            }
        }
        return new AgentLoopState(immutableMessages, validatedUsage, providerTurns, toolCalls, outputCharacters,
                validatedPhase, transcript.identity().messageIds(), transcript.identity().toolCallIds(), pending);
    }

    /**
     * Adds accepted USER inputs at a safe provider boundary.
     *
     * @param inputs accepted USER messages
     * @return the state containing the appended inputs
     */
    public AgentLoopState appendInputs(List<AgentMessage> inputs) {
        requirePhase(Phase.READY_FOR_PROVIDER);
        if (inputs.isEmpty()) {
            return this;
        }
        return appendClosedInputs(inputs, Phase.READY_FOR_PROVIDER);
    }

    /**
     * Reserves the next provider occurrence.
     *
     * @param budget run budgets
     * @return the state awaiting one Provider response
     */
    public AgentLoopState beginProviderTurn(RunLimits budget) {
        requirePhase(Phase.READY_FOR_PROVIDER);
        int next;
        try {
            next = Math.addExact(providerTurns, 1);
        } catch (ArithmeticException overflow) {
            throw budgetFailure("budget.provider-turns", "Provider turn budget was exhausted");
        }
        if (next > budget.maxProviderTurns()) {
            throw budgetFailure("budget.provider-turns", "Provider turn budget was exhausted");
        }
        return copy(usage, next, toolCalls, outputCharacters, Phase.PROVIDER_PENDING, messages, messageIds, toolCallIds,
                pendingToolCallIds);
    }

    /**
     * Marks unavailable attempt usage without inventing a Provider response or transcript fact.
     *
     * @return copied state retaining known amounts but marking all usage fields as unreported
     */
    public AgentLoopState withUnreportedProviderUsage() {
        ModelUsage unknown = usage.asIncomplete();
        return copy(unknown, providerTurns, toolCalls, outputCharacters, phase, messages, messageIds, toolCallIds,
                pendingToolCallIds);
    }

    /**
     * Accounts terminal failure evidence without fabricating an assistant message.
     *
     * @param observed usage observed with the terminal Provider failure
     * @return state with cumulative failure usage and unchanged transcript and phase
     */
    public AgentLoopState recordProviderFailure(ModelUsage observed) {
        requirePhase(Phase.PROVIDER_PENDING);
        ModelUsage cumulative;
        try {
            cumulative = usage.plus(Objects.requireNonNull(observed, "observed"));
        } catch (ArithmeticException overflow) {
            throw budgetFailure("budget.usage-overflow", "Cumulative model usage exceeded the runtime range");
        }
        return copy(cumulative, providerTurns, toolCalls, outputCharacters, phase, messages, messageIds, toolCallIds,
                pendingToolCallIds);
    }

    /**
     * Accounts one exact Provider response before it is admitted to history.
     * This split preserves response usage when cancellation wins immediately
     * after the Provider boundary without admitting new work.
     *
     * @param response exact Provider observation
     * @return the response with cumulative usage accounted
     */
    public RecordedResponse recordProviderResponse(ModelResponse response) {
        requirePhase(Phase.PROVIDER_PENDING);
        ModelResponse validated = validateProviderResponse(response);
        ModelUsage cumulative;
        try {
            cumulative = usage.plus(validated.usage());
        } catch (ArithmeticException overflow) {
            throw budgetFailure("budget.usage-overflow", "Cumulative model usage exceeded the runtime range");
        }
        AgentLoopState usageAccounted = copy(cumulative, providerTurns, toolCalls, outputCharacters,
                Phase.PROVIDER_PENDING, messages, messageIds, toolCallIds, pendingToolCallIds);
        return new RecordedResponse(usageAccounted, validated);
    }

    /**
     * Atomically applies the full deterministic Provider-response reduction.
     *
     * @param response exact Provider observation
     * @param budget run budgets
     * @return the state containing the admitted response
     */
    public AgentLoopState acceptProviderResponse(ModelResponse response, RunLimits budget) {
        RecordedResponse recorded = recordProviderResponse(response);
        AccountedResponse accounted = recorded.accountOutput(budget);
        accounted.enforceBudget(budget);
        return accounted.admit();
    }

    /**
     * Validates the structural Provider response boundary.
     *
     * @param response candidate Provider response
     * @return the validated response
     */
    public static ModelResponse validateProviderResponse(ModelResponse response) {
        ModelResponse validated = Objects.requireNonNull(response, "response");
        if (validated.message().role() != MessageRole.ASSISTANT) {
            throw failure(RunTermination.MODEL_FAILURE, "model.invalid-message-role",
                    "Model response message must have ASSISTANT role");
        }
        return validated;
    }

    /**
     * Reserves every ToolCall in the currently pending ordered batch.
     *
     * @param budget run budgets
     * @return the state containing the reserved Tool calls
     */
    public AgentLoopState reserveToolCalls(RunLimits budget) {
        requirePhase(Phase.TOOLS_PENDING);
        long next = (long) toolCalls + pendingToolCallIds.size();
        if (next > budget.maxToolCalls()) {
            throw budgetFailure("budget.tool-calls", "Tool call budget was exhausted");
        }
        return withToolCalls((int) next);
    }

    /**
     * Closes the exact pending ToolCall batch in Provider order.
     *
     * @param results ordered Tool result messages
     * @return the state ready for the next Provider turn
     */
    public AgentLoopState completeToolBatch(List<AgentMessage> results) {
        requirePhase(Phase.TOOLS_PENDING);
        List<AgentMessage> validated = List.copyOf(results);
        if (validated.size() != pendingToolCallIds.size()) {
            throw failure(RunTermination.INTERNAL_FAILURE, "runtime.invalid-tool-batch",
                    "Tool result batch does not close every pending call");
        }
        Set<MessageId> nextMessageIds = new HashSet<>(messageIds);
        for (int index = 0; index < validated.size(); index++) {
            AgentMessage result = validated.get(index);
            ToolCallId expected = pendingToolCallIds.get(index);
            if (result.role() != MessageRole.TOOL || result.inResponseTo().isEmpty()
                    || !result.inResponseTo().orElseThrow().equals(expected)) {
                throw failure(RunTermination.INTERNAL_FAILURE, "runtime.invalid-tool-batch",
                        "Tool result batch is not in Provider call order");
            }
            if (!nextMessageIds.add(result.id())) {
                throw failure(RunTermination.INTERNAL_FAILURE, "runtime.duplicate-message-id",
                        "Message ID was reused in one run: " + result.id().value());
            }
        }
        List<AgentMessage> nextMessages = append(messages, validated);
        try {
            AgentTranscript.persisted(nextMessages);
        } catch (IllegalArgumentException invalid) {
            throw failure(RunTermination.INTERNAL_FAILURE, "runtime.invalid-tool-batch", invalid.getMessage());
        }
        return copy(usage, providerTurns, toolCalls, outputCharacters, Phase.READY_FOR_PROVIDER, nextMessages,
                Set.copyOf(nextMessageIds), toolCallIds, List.of());
    }

    /**
     * Adds a steering/follow-up boundary after a candidate final answer.
     *
     * @param inputs accepted USER steering or follow-up messages
     * @return the state ready for the next Provider turn
     */
    public AgentLoopState continueAfterFinal(List<AgentMessage> inputs) {
        requirePhase(Phase.FINAL_PENDING);
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("inputs must not be empty");
        }
        return appendClosedInputs(inputs, Phase.READY_FOR_PROVIDER);
    }

    /**
     * Seals a final response after final admission and the control boundary.
     *
     * @return the completed state
     */
    public AgentLoopState complete() {
        requirePhase(Phase.FINAL_PENDING);
        return copy(usage, providerTurns, toolCalls, outputCharacters, Phase.COMPLETED, messages, messageIds,
                toolCallIds, pendingToolCallIds);
    }

    /**
     * Appends and seals the Runtime-sourced final assistant message for a successful completion Tool.
     *
     * @param finalMessage exact assistant message derived from the committed Tool result
     * @return completed state with the ordinary restorable transcript tail invariant
     */
    public AgentLoopState completeAfterTool(AgentMessage finalMessage) {
        requirePhase(Phase.READY_FOR_PROVIDER);
        AgentMessage validated = Objects.requireNonNull(finalMessage, "finalMessage");
        if (validated.role() != MessageRole.ASSISTANT || !validated.toolCalls().isEmpty()) {
            throw failure(RunTermination.INTERNAL_FAILURE, "runtime.invalid-tool-completion",
                    "Tool completion requires one final assistant message without Tool calls");
        }
        if (messageIds.contains(validated.id())) {
            throw failure(RunTermination.INTERNAL_FAILURE, "runtime.duplicate-message-id",
                    "Message ID was reused in one run: " + validated.id().value());
        }
        List<AgentMessage> nextMessages = append(messages, List.of(validated));
        try {
            AgentTranscript.persisted(nextMessages);
        } catch (IllegalArgumentException invalid) {
            throw failure(RunTermination.INTERNAL_FAILURE, "runtime.invalid-tool-completion", invalid.getMessage());
        }
        Set<MessageId> nextMessageIds = new HashSet<>(messageIds);
        nextMessageIds.add(validated.id());
        return copy(usage, providerTurns, toolCalls, outputCharacters, Phase.COMPLETED, nextMessages,
                Set.copyOf(nextMessageIds), toolCallIds, List.of());
    }

    /**
     * Revalidates all reserved work and observed usage against the Agent budget.
     *
     * @param budget run budgets
     */
    public void enforceBudget(RunLimits budget) {
        enforceRestorableBudget(budget);
        AgentModelBudget.enforceUsage(budget, usage, outputCharacters);
    }

    /**
     * Revalidates persisted bounds that can never legitimately be exceeded.
     *
     * <p>A terminal state may retain Provider-reported token or cost usage
     * beyond its limit because that fact is only known after dispatch. Work
     * reservations and output characters are bounded before the corresponding
     * state is created and therefore may never exceed their limits.</p>
     *
     * @param budget run budgets
     */
    public void enforceRestorableBudget(RunLimits budget) {
        Objects.requireNonNull(budget, "budget");
        if (providerTurns > budget.maxProviderTurns()) {
            throw budgetFailure("budget.provider-turns", "Provider turn budget was exhausted");
        }
        if (toolCalls > budget.maxToolCalls()) {
            throw budgetFailure("budget.tool-calls", "Tool call budget was exhausted");
        }
        if (outputCharacters > budget.maxOutputCharacters()) {
            throw budgetFailure("budget.output-characters", "Model output character budget was exhausted");
        }
    }

    /**
     * {@return the immutable transcript}
     */
    public List<AgentMessage> messages() {
        return messages;
    }

    /**
     * {@return cumulative observed model usage}
     */
    public ModelUsage usage() {
        return usage;
    }

    /**
     * {@return reserved Provider turn count}
     */
    public int providerTurns() {
        return providerTurns;
    }

    /**
     * {@return reserved Tool call count}
     */
    public int toolCalls() {
        return toolCalls;
    }

    /**
     * {@return exact observed output character count}
     */
    public long outputCharacters() {
        return outputCharacters;
    }

    /**
     * {@return current deterministic phase}
     */
    public Phase phase() {
        return phase;
    }

    /**
     * {@return unresolved ToolCall identifiers in Provider order}
     */
    public List<ToolCallId> pendingToolCallIds() {
        return pendingToolCallIds;
    }

    private AgentLoopState appendClosedInputs(List<AgentMessage> inputs, Phase nextPhase) {
        List<AgentMessage> validated = List.copyOf(inputs);
        Set<MessageId> nextMessageIds = new HashSet<>(messageIds);
        for (AgentMessage input : validated) {
            if (input.role() != MessageRole.USER) {
                throw failure(RunTermination.HOST_FAILURE, "runtime.transcript-invalid",
                        "Runtime boundary inputs must have USER role");
            }
            if (!nextMessageIds.add(input.id())) {
                throw failure(RunTermination.HOST_FAILURE, "runtime.duplicate-message-id",
                        "Message ID was reused in one run: " + input.id().value());
            }
        }
        List<AgentMessage> nextMessages = append(messages, validated);
        try {
            AgentTranscript.persisted(nextMessages);
        } catch (IllegalArgumentException invalid) {
            throw failure(RunTermination.HOST_FAILURE, "runtime.transcript-invalid", invalid.getMessage());
        }
        return copy(usage, providerTurns, toolCalls, outputCharacters, nextPhase, nextMessages,
                Set.copyOf(nextMessageIds), toolCallIds, List.of());
    }

    private AgentLoopState admit(ModelResponse response) {
        Set<MessageId> nextMessageIds = new HashSet<>(messageIds);
        AgentMessage message = response.message();
        if (!nextMessageIds.add(message.id())) {
            throw failure(RunTermination.MODEL_FAILURE, "model.duplicate-message-id",
                    "Message ID was reused in one run: " + message.id().value());
        }
        Set<ToolCallId> nextToolCallIds = new HashSet<>(toolCallIds);
        List<ToolCallId> pending = new ArrayList<>(message.toolCalls().size());
        for (ToolCall call : message.toolCalls()) {
            if (!nextToolCallIds.add(call.id())) {
                throw failure(RunTermination.MODEL_FAILURE, "model.duplicate-tool-call-id",
                        "Provider reused tool call ID: " + call.id().value());
            }
            pending.add(call.id());
        }
        List<AgentMessage> nextMessages = append(messages, List.of(message));
        return copy(usage, providerTurns, toolCalls, outputCharacters,
                pending.isEmpty() ? Phase.FINAL_PENDING : Phase.TOOLS_PENDING, nextMessages, Set.copyOf(nextMessageIds),
                Set.copyOf(nextToolCallIds), List.copyOf(pending));
    }

    private AgentLoopState withToolCalls(int nextToolCalls) {
        return copy(usage, providerTurns, nextToolCalls, outputCharacters, phase, messages, messageIds, toolCallIds,
                pendingToolCallIds);
    }

    private AgentLoopState copy(ModelUsage nextUsage, int nextProviderTurns, int nextToolCalls,
            long nextOutputCharacters, Phase nextPhase, List<AgentMessage> nextMessages, Set<MessageId> nextMessageIds,
            Set<ToolCallId> nextToolCallIds, List<ToolCallId> nextPendingToolCallIds) {
        return new AgentLoopState(nextMessages, nextUsage, nextProviderTurns, nextToolCalls, nextOutputCharacters,
                nextPhase, nextMessageIds, nextToolCallIds, nextPendingToolCallIds);
    }

    private void requirePhase(Phase expected) {
        if (phase != expected) {
            throw new IllegalStateException("Expected Agent loop phase " + expected + " but was " + phase);
        }
    }

    private static List<AgentMessage> append(List<AgentMessage> existing, List<AgentMessage> added) {
        List<AgentMessage> result = new ArrayList<>(existing.size() + added.size());
        result.addAll(existing);
        result.addAll(added);
        return List.copyOf(result);
    }

    private static Failure budgetFailure(String reasonCode, String message) {
        return failure(RunTermination.LIMIT_REACHED, reasonCode, message);
    }

    private static Failure failure(RunTermination termination, String reasonCode, String message) {
        return new Failure(termination, reasonCode, message);
    }

    /**
     * Accounted response whose admission remains an explicit safe boundary.
     */
    public static final class RecordedResponse {
        private final AgentLoopState usageAccounted;
        private final ModelResponse response;

        private RecordedResponse(AgentLoopState usageAccounted, ModelResponse response) {
            this.usageAccounted = usageAccounted;
            this.response = response;
        }

        /**
         * {@return state with cumulative Provider usage accounted}
         */
        public AgentLoopState usageAccounted() {
            return usageAccounted;
        }

        /**
         * Accounts the exact bounded Provider response payload.
         *
         * @param budget run budgets
         * @return the response with output characters accounted
         */
        public AccountedResponse accountOutput(RunLimits budget) {
            long characters = AgentModelBudget.reserveOutput(usageAccounted.outputCharacters, response, budget);
            AgentLoopState state = usageAccounted.copy(usageAccounted.usage, usageAccounted.providerTurns,
                    usageAccounted.toolCalls, characters, Phase.PROVIDER_PENDING, usageAccounted.messages,
                    usageAccounted.messageIds, usageAccounted.toolCallIds, usageAccounted.pendingToolCallIds);
            return new AccountedResponse(state, response);
        }
    }

    /**
     * Provider response with usage and exact output payload already counted.
     */
    public static final class AccountedResponse {
        private final AgentLoopState state;
        private final ModelResponse response;

        private AccountedResponse(AgentLoopState state, ModelResponse response) {
            this.state = state;
            this.response = response;
        }

        /**
         * {@return state with usage and output payload accounted}
         */
        public AgentLoopState state() {
            return state;
        }

        /**
         * {@return exact provider response awaiting admission}
         */
        public ModelResponse response() {
            return response;
        }

        /**
         * Enforces usage budgets before admission.
         *
         * @param budget run budgets
         */
        public void enforceBudget(RunLimits budget) {
            AgentModelBudget.enforceUsage(budget, state.usage, state.outputCharacters);
        }

        /**
         * {@return state containing the admitted Provider response}
         */
        public AgentLoopState admit() {
            return state.admit(response);
        }
    }

    /**
     * Classified deterministic transition failure.
     */
    public static final class Failure extends RuntimeException {
        /**
         * Terminal classification.
         */
        private final RunTermination termination;
        /**
         * Stable failure code.
         */
        private final String reasonCode;

        Failure(RunTermination termination, String reasonCode, String message) {
            super(message);
            this.termination = Objects.requireNonNull(termination, "termination");
            this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
        }

        /**
         * {@return terminal classification}
         */
        public RunTermination termination() {
            return termination;
        }

        /**
         * {@return stable failure code}
         */
        public String reasonCode() {
            return reasonCode;
        }
    }
}
