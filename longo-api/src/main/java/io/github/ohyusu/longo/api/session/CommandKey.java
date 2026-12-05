package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Exact caller-retained opaque identity; construction grants no authority.
 */
public final class CommandKey {
    private final String value;

    private CommandKey(String value) {
        this.value = WireScalars.opaqueRef(value, "commandKey");
    }

    /**
     * Creates an exact caller-retained command key without admitting a command.
     *
     * @param value opaque key whose exact text identifies the caller's original intent
     * @return immutable command key
     */
    public static CommandKey of(String value) {
        return new CommandKey(value);
    }

    /**
     * Returns the exact caller-retained key text.
     *
     * @return the exact caller-retained key text
     */
    public String value() {
        return value;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CommandKey that && value.equals(that.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return "CommandKey[redacted]";
    }
}
