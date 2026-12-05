package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Complete identity of a Session in one authority scope.
 *
 * <p>Construction validates exact opaque syntax only. It establishes neither
 * existence, ancestry authorization nor permission to access the target.</p>
 */
public final class SessionRef {
    private final String scope;
    private final String sessionId;

    private SessionRef(String scope, String sessionId) {
        this.scope = WireScalars.opaqueRef(scope, "scope");
        this.sessionId = WireScalars.opaqueRef(sessionId, "sessionId");
    }

    /**
     * Creates an exact identity without parsing meaning from its components.
     *
     * @param scope complete parent identity
     * @param sessionId exact opaque local identity
     * @return immutable complete identity
     */
    public static SessionRef of(String scope, String sessionId) {
        return new SessionRef(scope, sessionId);
    }

    /**
     * Returns the complete authority scope containing this Session.
     *
     * @return exact parent identity
     */
    public String scope() {
        return scope;
    }

    /**
     * Returns the opaque Session identity within its declared scope.
     *
     * @return exact opaque local identity
     */
    public String sessionId() {
        return sessionId;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof SessionRef that && scope.equals(that.scope) && sessionId.equals(that.sessionId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, sessionId);
    }

    @Override
    public String toString() {
        return "SessionRef[redacted]";
    }
}
