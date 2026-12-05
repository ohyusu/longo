package io.github.ohyusu.longo.harness.session.input;

import java.util.Objects;
import java.util.Optional;

/**
 * Authoritative result and current item for one retained-input mutation.
 *
 * @param outcome closed mutation outcome
 * @param item current retained item, absent only when not found
 */
public record SessionInputMutationResult(SessionInputMutationOutcome outcome, Optional<SessionInputItem> item) {
    /**
     * Validates the closed outcome and optional current item.
     *
     * @param outcome closed mutation outcome
     * @param item current retained item, absent only when not found
     */
    public SessionInputMutationResult {
        outcome = Objects.requireNonNull(outcome, "outcome");
        item = Objects.requireNonNull(item, "item");
        if (outcome != SessionInputMutationOutcome.NOT_FOUND && item.isEmpty()) {
            throw new IllegalArgumentException("A found mutation result must include the current item");
        }
    }
}
