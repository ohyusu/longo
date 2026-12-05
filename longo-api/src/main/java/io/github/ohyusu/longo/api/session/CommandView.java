package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Observation of an accepted command and its current application state. Structural validation grants no authority or execution guarantee.
 */
public final class CommandView {
    private final CommandReceipt receipt;
    private final Optional<ControlObservation> control;

    private CommandView(CommandReceipt receipt, Optional<ControlObservation> control) {
        this.receipt = Objects.requireNonNull(receipt, "receipt");
        this.control = Objects.requireNonNull(control, "control");
        boolean controlled = switch(receipt.kind()) {
            case CANCEL_TURN,PAUSE_TURN,RESUME_TURN,RESPOND,CLOSE_NEW_WORK,SEAL_COMMANDS -> true;
            case CREATE_SESSION,FORK_SESSION,SUBMIT,UPDATE_SESSION,SUBMIT_CHILD,SETTLE_CHILD_WORK,CONTRIBUTE_MEMORY,REVOKE_MEMORY_SOURCE,PREPARE_CONTEXT,CANCEL_CONTEXT_WORK -> false;
        };
        ObservationValues.require(control.isPresent() == controlled);
        control.ifPresent(c -> {
            ObservationValues.require(
                    c.commandRef().equals(receipt.commandRef()) && c.target().equals(receipt.result()));
            ObservationValues.require(c.revision() >= receipt.admittedRevision());
        });
    }

    /**
     * Combines an immutable original receipt with the matching control observation when its command kind requires one.
     *
     * @param receipt original admission receipt; its profile and target remain unchanged
     * @param control matching control application observation at or after admission, absent for create, submit and update
     * @return structurally consistent command view
     */
    public static CommandView of(CommandReceipt receipt, Optional<ControlObservation> control) {
        return new CommandView(receipt, control);
    }

    /**
     * Returns the immutable original admission receipt.
     *
     * @return the immutable original admission receipt
     */
    public CommandReceipt receipt() {
        return receipt;
    }

    /**
     * Returns the optional control-application observation required for control command kinds.
     *
     * @return the optional control-application observation required for control command kinds
     */
    public Optional<ControlObservation> control() {
        return control;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof CommandView that && receipt.equals(that.receipt) && control.equals(that.control);
    }

    @Override
    public int hashCode() {
        return Objects.hash(receipt, control);
    }

    @Override
    public String toString() {
        return "CommandView[redacted]";
    }
}
