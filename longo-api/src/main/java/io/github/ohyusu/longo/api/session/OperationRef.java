package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Identity of an original operation occurrence in its owning Turn. Structural validation grants no authority or execution guarantee.
 */
public final class OperationRef {
    private final String scope;
    private final String operationId;

    private OperationRef(String scope, String operationId) {
        this.scope = WireScalars.opaqueRef(scope, "scope");
        this.operationId = WireScalars.opaqueRef(operationId, "operationId");
    }

    /**
     * Creates an opaque operation identity without resolving or authorizing it.
     *
     * @param scope exact authority scope containing the operation
     * @param operationId exact opaque operation identity within that scope
     * @return immutable scoped operation reference
     */
    public static OperationRef of(String scope, String operationId) {
        return new OperationRef(scope, operationId);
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
     * Returns the exact opaque operation identity within its scope.
     *
     * @return the exact opaque operation identity within its scope
     */
    public String operationId() {
        return operationId;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof OperationRef that && scope.equals(that.scope) && operationId.equals(
                        that.operationId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, operationId);
    }

    @Override
    public String toString() {
        return "OperationRef[redacted]";
    }
}
