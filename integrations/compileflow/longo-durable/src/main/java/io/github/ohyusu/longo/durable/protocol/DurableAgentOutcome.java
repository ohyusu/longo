package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import java.util.Objects;
import java.util.Optional;

/**
 * Serializer-safe terminal classification returned by the Durable Agent Process.
 *
 * <p>A Process may complete successfully while the Agent task has a known
 * non-success outcome. Keeping that distinction explicit prevents a
 * deterministic Agent failure from being retried as Segment machinery fault.</p>
 */
public record DurableAgentOutcome(boolean terminal, RunTermination termination, String reasonCode, String reason,
        String structuredOutputSchema, String structuredOutputJson) {
    private static final int MAX_REASON_CODE = 128;
    private static final int MAX_REASON = 2_048;

    /**
     * Validates that active and terminal outcome facts cannot be mixed.
     *
     * @param terminal whether this outcome closes the Agent run
     * @param termination terminal classification, or {@code null} while active
     * @param reasonCode stable terminal reason code, or empty while active
     * @param reason bounded terminal explanation, or empty while active
     * @param structuredOutputSchema validated final output schema, or empty
     * @param structuredOutputJson validated final JSON, or empty
     */
    public DurableAgentOutcome {
        if (!terminal) {
            if (termination != null || !Objects.requireNonNull(reasonCode, "reasonCode").isEmpty()
                    || !Objects.requireNonNull(reason, "reason").isEmpty()
                    || !Objects.requireNonNull(structuredOutputSchema, "structuredOutputSchema").isEmpty()
                    || !Objects.requireNonNull(structuredOutputJson, "structuredOutputJson").isEmpty()) {
                throw new IllegalArgumentException("An active Durable Agent outcome cannot contain terminal facts");
            }
        } else {
            termination = Objects.requireNonNull(termination, "termination");
            reasonCode = bounded(reasonCode, "reasonCode", MAX_REASON_CODE);
            reason = bounded(reason, "reason", MAX_REASON);
            structuredOutputSchema = Objects.requireNonNull(structuredOutputSchema, "structuredOutputSchema");
            structuredOutputJson = Objects.requireNonNull(structuredOutputJson, "structuredOutputJson");
            if (structuredOutputSchema.isEmpty() != structuredOutputJson.isEmpty()) {
                throw new IllegalArgumentException("Structured output schema and JSON must be present together");
            }
            if (termination != RunTermination.COMPLETED && !structuredOutputSchema.isEmpty()) {
                throw new IllegalArgumentException("Only a completed Agent outcome may contain structured output");
            }
        }
    }

    /**
     * Creates the only non-terminal value admitted to an active frame.
     *
     * @return active outcome
     */
    public static DurableAgentOutcome active() {
        return new DurableAgentOutcome(false, null, "", "", "", "");
    }

    /**
     * Creates one classified terminal Agent outcome.
     *
     * @param termination terminal run classification
     * @param reasonCode stable machine-readable reason code
     * @param reason bounded human-readable explanation
     * @return terminal outcome
     */
    public static DurableAgentOutcome terminal(RunTermination termination, String reasonCode, String reason) {
        return new DurableAgentOutcome(true, termination, reasonCode, reason, "", "");
    }

    /**
     * Creates the successful terminal Agent outcome.
     *
     * @return completed outcome
     */
    public static DurableAgentOutcome completed() {
        return completed(Optional.empty());
    }

    /**
     * Creates a successful terminal outcome with its validated final value.
     *
     * @param structuredOutput optional schema-validated final JSON
     * @return completed outcome
     */
    public static DurableAgentOutcome completed(Optional<StructuredOutput> structuredOutput) {
        Optional<StructuredOutput> output = Objects.requireNonNull(structuredOutput, "structuredOutput");
        return terminal(RunTermination.COMPLETED, "run.completed", "Agent produced a final response",
                output.map(StructuredOutput::schemaName).orElse(""), output.map(StructuredOutput::json).orElse(""));
    }

    private static DurableAgentOutcome terminal(RunTermination termination, String reasonCode, String reason,
            String schema, String json) {
        return new DurableAgentOutcome(true, termination, reasonCode, reason, schema, json);
    }

    /**
     * Returns the validated final structured value when one was committed.
     *
     * @return optional schema-validated final JSON
     */
    public Optional<StructuredOutput> structuredOutput() {
        return structuredOutputSchema.isEmpty()
                ? Optional.empty()
                : Optional.of(new StructuredOutput(structuredOutputSchema, structuredOutputJson));
    }

    @Override
    public String toString() {
        return terminal
                ? "DurableAgentOutcome[termination=" + termination + ", reasonCode=" + reasonCode
                + ", reason=<redacted>]"
                : "DurableAgentOutcome[active]";
    }

    private static String bounded(String value, String name, int maximum) {
        String checked = Objects.requireNonNull(value, name);
        if (checked.isBlank() || checked.length() > maximum) {
            throw new IllegalArgumentException(name + " must be non-blank and bounded");
        }
        return checked;
    }
}
