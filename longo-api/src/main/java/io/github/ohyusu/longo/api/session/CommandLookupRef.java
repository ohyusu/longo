package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Original lookup identity, available before sending; never replaces an unknown original scope.
 */
public final class CommandLookupRef {
    private final String scope;
    private final CommandKey key;

    private CommandLookupRef(String scope, CommandKey key) {
        this.scope = WireScalars.opaqueRef(scope, "scope");
        this.key = Objects.requireNonNull(key, "key");
    }

    /**
     * Binds an original command key to its original authority scope.
     *
     * @param scope exact scope retained before sending the command
     * @param key original caller-assigned command key
     * @return immutable lookup identity; it does not prove admission
     */
    public static CommandLookupRef of(String scope, CommandKey key) {
        return new CommandLookupRef(scope, key);
    }

    /**
     * Returns the original authority scope used for lookup.
     *
     * @return the original authority scope used for lookup
     */
    public String scope() {
        return scope;
    }

    /**
     * Returns the caller's original command key.
     *
     * @return the caller's original command key
     */
    public CommandKey key() {
        return key;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CommandLookupRef that && scope.equals(that.scope) && key.equals(that.key);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, key);
    }

    @Override
    public String toString() {
        return "CommandLookupRef[redacted]";
    }
}
