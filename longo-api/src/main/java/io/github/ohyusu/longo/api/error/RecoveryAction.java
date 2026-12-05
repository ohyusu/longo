package io.github.ohyusu.longo.api.error;

import java.util.Objects;

/**
 * A recovery action described by an error, not an instruction to execute it.
 *
 * <p>This unstable first-party value establishes no authority, permission,
 * retention coverage or safe retry condition. Unknown-code actions remain
 * diagnostic even when their kinds are understood.</p>
 */
public final class RecoveryAction {
    private final Kind kind;

    private RecoveryAction(Kind kind) {
        this.kind = Objects.requireNonNull(kind, "kind");
    }

    /**
     * Creates a structural action value without performing it.
     *
     * @param kind exact action kind
     * @return immutable action description
     */
    public static RecoveryAction of(Kind kind) {
        return new RecoveryAction(kind);
    }

    /**
     * {@return described action kind, not execution permission}
     */
    public Kind kind() {
        return kind;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof RecoveryAction that && kind == that.kind;
    }

    @Override
    public int hashCode() {
        return kind.hashCode();
    }

    @Override
    public String toString() {
        return "RecoveryAction[redacted]";
    }

    /**
     * Defined recovery descriptions; none performs an action automatically.
     */
    public enum Kind {
        /**
         * Query the original scope and key under current disclosure permission.
         */
        LOOKUP_ORIGINAL,
        /**
         * Resend only the original intent after permission and coverage checks.
         */
        RESEND_ORIGINAL_IF_AUTHORIZED_AND_COVERED,
        /**
         * Restore the permission needed by the original operation.
         */
        RESTORE_PERMISSION,
        /**
         * Restore the exact retained material or implementation.
         */
        RESTORE_EXACT_MATERIAL,
        /**
         * Obtain a new authorized observation snapshot.
         */
        NEW_SNAPSHOT,
        /**
         * Correct the request; changed intent is not an original-key retry.
         */
        CORRECT_REQUEST,
        /**
         * Require explicit reconciliation of available facts.
         */
        MANUAL_RECONCILIATION,
        /**
         * Do not perform an automatic retry.
         */
        DO_NOT_AUTOMATICALLY_RETRY
    }
}
