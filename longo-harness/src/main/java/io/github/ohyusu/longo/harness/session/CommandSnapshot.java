package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.util.Objects;
import java.util.Optional;

/**
 * Original admission plus current application knowledge; a read never applies control.
 *
 * @param receipt original admission receipt
 * @param controlDisposition current application knowledge for controls; empty for SUBMIT and UPDATE_SESSION
 */
public record CommandSnapshot(CommandReceipt receipt, Optional<ControlDisposition> controlDisposition) {
    /**
     * Validates the admission and its command-kind-specific application knowledge.
     *
     * @param receipt original admission receipt
     * @param controlDisposition application knowledge for controls, empty for SUBMIT and UPDATE_SESSION
     */
    public CommandSnapshot {
        Objects.requireNonNull(receipt, "receipt");
        Objects.requireNonNull(controlDisposition, "controlDisposition");
        boolean control = switch(receipt.kind()){case CANCEL_TURN,PAUSE_TURN,RESUME_TURN,CLOSE_NEW_WORK,SEAL_COMMANDS -> true;case SUBMIT,UPDATE_SESSION,SUBMIT_CHILD,SETTLE_CHILD_WORK,CONTRIBUTE_MEMORY,REVOKE_MEMORY_SOURCE,PREPARE_CONTEXT,CANCEL_CONTEXT_WORK -> false;case CREATE_SESSION,FORK_SESSION,RESPOND -> throw new IllegalArgumentException("Not a Local Session command");};
        if (control != controlDisposition.isPresent()) {
            throw new IllegalArgumentException("Control disposition must match command kind");
        }
    }
}
