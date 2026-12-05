package io.github.ohyusu.longo.harness.session;

import java.util.Objects;

/**
 * Case-sensitive opaque command identity, with no trimming or decoding.
 */
public final class CommandKeys {
    private CommandKeys() {
    }

    /**
     * Validates the application-level token; HTTP field OWS is transport syntax.
     *
     * @param key exact application-level opaque command key
     * @return the same unmodified key after validation
     */
    public static String require(String key) {
        Objects.requireNonNull(key, "idempotencyKey");
        if (key.isEmpty() || key.length() > 256) {
            throw new IllegalArgumentException("Invalid idempotency key");
        }
        for (int i = 0; i < key.length(); i++) {
            char value = key.charAt(i);
            if (!(value >= 'A' && value <= 'Z' || value >= 'a' && value <= 'z' || value >= '0' && value <= '9'
                    || value == '.' || value == '_' || value == '~' || value == '-')) {
                throw new IllegalArgumentException("Idempotency key must be an ASCII opaque token");
            }
        }
        return key;
    }
}
