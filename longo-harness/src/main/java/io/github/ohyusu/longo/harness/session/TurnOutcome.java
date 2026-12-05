package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Safe public terminal projection without Provider items, prompts, or exception graphs.
 *
 * @param turnId business turn identity
 * @param status final lifecycle classification
 * @param text admitted final answer, empty when no answer was committed
 * @param termination optional runtime termination (absent when never started)
 * @param failureCode stable code without internal failure details
 * @param finishedAt outcome publication time
 * @param verification verification status, independent of execution success
 */
public record TurnOutcome(String turnId, TurnStatus status, String text, Optional<RunTermination> termination,
        Optional<String> failureCode, Instant finishedAt, String verification) {
    /**
     * Validates an immutable terminal projection.
     *
     * @param turnId business turn identity
     * @param status final lifecycle classification
     * @param text admitted final answer, empty when no answer was committed
     * @param termination optional runtime termination (absent when never started)
     * @param failureCode stable code without internal failure details
     * @param finishedAt outcome publication time
     * @param verification verification status, required to be {@code NOT_REQUESTED} for this local outcome
     */
    public TurnOutcome {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(termination, "termination");
        Objects.requireNonNull(failureCode, "failureCode");
        Objects.requireNonNull(finishedAt, "finishedAt");
        if (!status.terminal() || !"NOT_REQUESTED".equals(verification)) {
            throw new IllegalArgumentException("Invalid local turn outcome");
        }
    }

    @Override
    public String toString() {
        return "TurnOutcome[turnId=" + turnId + ", status=" + status + ", textChars=" + text.length()
                + ", verification=" + verification + ']';
    }
}
