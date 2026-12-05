package io.github.ohyusu.longo.protocol.decode;

import java.util.Objects;

/**
 * Input-free failure while reading structural profile declarations.
 *
 * <p>This first-party diagnostic does not establish deployment qualification,
 * command admission, or a change to a previously verified receipt.</p>
 * @hidden
 */
public final class ProfileReadException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    /**
     * Input-free category retained for this failed profile or offer read.
     *
     * @serial Fixed category only; no input content, location or original cause is retained.
     */
    private final Reason reason;

    ProfileReadException(Reason reason) {
        super(message(Objects.requireNonNull(reason, "reason")), null);
        this.reason = reason;
    }

    /**
     * Returns the fixed category of the failed profile or offer read.
     *
     * @return input-free profile or offer failure category
     */
    public Reason reason() {
        return reason;
    }

    @Override
    public String toString() {
        return "ProfileReadException[" + reason + ']';
    }

    private static String message(Reason reason) {
        return switch (reason) {
            case BYTE_LIMIT -> "Profile input exceeds the byte limit";
            case INVALID_PROFILE -> "Profile does not match the selected contract";
            case UNSUPPORTED_PROFILE -> "Profile identity or version is unsupported";
            case DIGEST_MISMATCH -> "Profile digest does not match the canonical value";
            case INVALID_OFFER -> "Profile offer does not match the selected contract";
        };
    }

    /**
     * First-party categories, not authority error codes.
     */
    public enum Reason {
        /**
         * Original input exceeds its explicit transport bound.
         */
        BYTE_LIMIT,
        /**
         * The effective profile has invalid shape or inconsistent semantics.
         */
        INVALID_PROFILE,
        /**
         * The selected identity or version has no supported interpretation.
         */
        UNSUPPORTED_PROFILE,
        /**
         * The declared digest is invalid or differs from the canonical value.
         */
        DIGEST_MISMATCH,
        /**
         * The advertised offer has invalid shape or fields.
         */
        INVALID_OFFER
    }
}
