package io.github.ohyusu.longo.durable.binding;

import java.util.Objects;

/**
 * Exact semantic capability binding retained for a Durable Agent run.
 */
public record DurableAgentBindingDigest(String value) {
    /**
     * Validates one lowercase SHA-256 binding digest.
     *
     * @param value exact lowercase SHA-256 value
     */
    public DurableAgentBindingDigest {
        value = DurableBindingIdentities.requireDigest(Objects.requireNonNull(value, "value"), "value");
    }
}
