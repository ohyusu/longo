package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.util.Objects;
import java.util.Optional;

/**
 * One turn at the snapshot's atomic revision.
 * @param receipt original command receipt
 * @param status current lifecycle
 * @param outcome terminal outcome, if any
 */
public record TurnSnapshot(CommandReceipt receipt, TurnStatus status, Optional<TurnOutcome> outcome) {
    /**
     * Freezes one turn's public facts.
     *
     * @param receipt original command receipt
     * @param status current lifecycle
     * @param outcome terminal outcome, if any
     */
    public TurnSnapshot {
        Objects.requireNonNull(receipt, "receipt");
        if (receipt.kind() != CommandReceipt.Kind.SUBMIT) throw new IllegalArgumentException("Turn requires a submit receipt");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(outcome, "outcome");
    }
}
