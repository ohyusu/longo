package io.github.ohyusu.longo.api.runtime;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable terminal result of an agent run.
 *
 * <p>The transcript preserves heterogeneous Provider-visible content. A
 * terminal answer is deliberately narrower and must be text-only so every
 * result consumer receives one lossless value; final admission rejects a
 * resource-bearing candidate before it can be committed.</p>
 *
 * @param runId run identity
 * @param termination classified terminal outcome
 * @param text committed final text, or empty when no answer committed
 * @param structuredOutput optional validated structured result
 * @param messages authoritative in-run transcript
 * @param usage cumulative provider usage
 * @param startedAt run start time
 * @param finishedAt run completion time
 * @param terminalFailure exact reason facts for a non-completed run
 * @param controlSettlementFailure bounded control-settlement diagnostic, when any
 */
public record AgentResult(RunId runId, RunTermination termination, String text,
        Optional<StructuredOutput> structuredOutput, List<AgentMessage> messages, ModelUsage usage, Instant startedAt,
        Instant finishedAt, Optional<RunFailure> terminalFailure, Optional<String> controlSettlementFailure) {
    /**
     * Maximum UTF-16 code units in one committed final answer.
     */
    public static final int MAX_TEXT_CHARACTERS = 4_194_304;

    /**
     * Validates and freezes a terminal run result.
     *
     * @param runId run identity
     * @param termination classified terminal outcome
     * @param text committed final text, or empty when no answer committed
     * @param structuredOutput optional validated structured result
     * @param messages authoritative in-run transcript
     * @param usage cumulative provider usage
     * @param startedAt run start time
     * @param finishedAt run completion time
     * @param terminalFailure exact reason facts for a non-completed run
     * @param controlSettlementFailure bounded control-settlement diagnostic, when any
     */
    public AgentResult {
        runId = Objects.requireNonNull(runId, "runId");
        termination = Objects.requireNonNull(termination, "termination");
        text = ApiValues.requireContent(text, "text", MAX_TEXT_CHARACTERS);
        structuredOutput = Objects.requireNonNull(structuredOutput, "structuredOutput");
        messages = ApiValues.immutableList(messages, "messages");
        usage = Objects.requireNonNull(usage, "usage");
        startedAt = Objects.requireNonNull(startedAt, "startedAt");
        finishedAt = Objects.requireNonNull(finishedAt, "finishedAt");
        terminalFailure = Objects.requireNonNull(terminalFailure, "terminalFailure");
        controlSettlementFailure = Objects
            .requireNonNull(controlSettlementFailure, "controlSettlementFailure")
            .map(value -> ApiValues.requireText(value, "controlSettlementFailure", 2_048));
        if (finishedAt.isBefore(startedAt)) {
            throw new IllegalArgumentException("finishedAt cannot be before startedAt");
        }
        if ((termination == RunTermination.COMPLETED) == terminalFailure.isPresent()) {
            throw new IllegalArgumentException("Exactly non-completed runs require terminalFailure");
        }
    }

    /**
     * Creates a result without structured output.
     *
     * @param runId run identity
     * @param termination classified terminal outcome
     * @param text committed final text
     * @param messages authoritative in-run transcript
     * @param usage cumulative provider usage
     * @param startedAt run start time
     * @param finishedAt run completion time
     * @param terminalFailure exact reason facts for a non-completed run
     * @param controlSettlementFailure bounded control-settlement diagnostic, when any
     */
    public AgentResult(RunId runId, RunTermination termination, String text, List<AgentMessage> messages,
            ModelUsage usage, Instant startedAt, Instant finishedAt, Optional<RunFailure> terminalFailure,
            Optional<String> controlSettlementFailure) {
        this(runId, termination, text, Optional.empty(), messages, usage, startedAt, finishedAt, terminalFailure,
                controlSettlementFailure);
    }

    @Override
    public String toString() {
        return "AgentResult[runId=" + runId + ", termination=" + termination + ", textChars=" + text.length()
                + ", structured=" + structuredOutput.isPresent() + ", messages=" + messages.size()
                + ", terminalFailure=" + terminalFailure.isPresent() + ", controlSettlementFailure="
                + controlSettlementFailure.isPresent() + ']';
    }
}
