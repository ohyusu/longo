package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Exact identity of a command in one authority scope.
 *
 * <p>This unstable first-party value validates syntax only. It does not prove
 * that the command exists, was accepted or is accessible to its holder.</p>
 */
public final class CommandRef {
    private final String scope;
    private final String commandId;

    private CommandRef(String scope, String commandId) {
        this.scope = WireScalars.opaqueRef(scope, "scope");
        this.commandId = WireScalars.opaqueRef(commandId, "commandId");
    }

    /**
     * Creates an exact reference without resolving it.
     *
     * @param scope exact opaque authority scope
     * @param commandId exact opaque command identity
     * @return immutable structural reference
     */
    public static CommandRef of(String scope, String commandId) {
        return new CommandRef(scope, commandId);
    }

    /**
     * Returns the exact opaque authority scope.
     *
     * @return the exact opaque authority scope
     */
    public String scope() {
        return scope;
    }

    /**
     * Returns the exact opaque command identity.
     *
     * @return the exact opaque command identity
     */
    public String commandId() {
        return commandId;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof CommandRef that && scope.equals(that.scope) && commandId.equals(that.commandId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, commandId);
    }

    @Override
    public String toString() {
        return "CommandRef[redacted]";
    }
}
