package io.github.ohyusu.longo.durable.session;

import java.time.Instant;
import java.util.Optional;

/**
 * Mutable control knowledge at one authority revision, separate from the original receipt.
 * @hidden
 */
public record ControlView(Application application, String code, long revision, Optional<String> basis,
        Optional<Instant> observedAt, Optional<String> evidenceRef) {
    /** Knowledge of control application, independently of command acceptance. */
    public enum Application {
        /** The accepted control awaits authoritative application evidence. */
        PENDING,
        /** The authority cannot yet establish whether the control was applied. */
        UNKNOWN,
        /** Retained evidence confirms application to the exact target. */
        APPLIED,
        /** Retained evidence confirms that this control was not applied. */
        NOT_APPLIED
    }
}
