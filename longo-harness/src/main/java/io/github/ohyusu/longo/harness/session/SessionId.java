package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Identity of an append-only conversation session.
 *
 * @param value non-blank identity text
 */
public record SessionId(String value) {
    /**
     * Validates a session identity.
     *
     * @param value non-blank identity text
     */
    public SessionId {
        value = ApiValues.requireText(value, "value", 160);
    }

    /**
     * Creates a validated session identity.
     *
     * @param value non-blank identity text
     * @return validated identity
     */
    public static SessionId of(String value) {
        return new SessionId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
