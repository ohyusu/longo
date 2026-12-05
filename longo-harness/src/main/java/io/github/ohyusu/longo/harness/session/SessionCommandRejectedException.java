package io.github.ohyusu.longo.harness.session;

import java.util.Objects;

/**
 * Authoritative pre-admission refusal of this attempt; not a historical negative receipt.
 */
public final class SessionCommandRejectedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    /**
     * Rejection code retained as the serialized diagnostic.
     */
    private final String code;

    /**
     * Creates a refusal of the current command admission attempt.
     *
     * @param code machine-readable rejection code
     */
    public SessionCommandRejectedException(String code) {
        super(Objects.requireNonNull(code, "code"));
        this.code = code;
    }

    /**
     * Returns the rejection code for this admission attempt.
     *
     * @return original rejection code
     */
    public String code() {
        return code;
    }
}
