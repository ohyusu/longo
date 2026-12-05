package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Exact caller-retained opaque identity; construction grants no authority.
 */
public final class ParentScopeRef {
    private final String value;

    private ParentScopeRef(String value) {
        this.value = WireScalars.opaqueRef(value, "scope");
    }

    /**
     * Retains an exact parent authority scope without proving access or child admission.
     *
     * @param value opaque parent authority scope text
     * @return immutable parent-scope reference
     */
    public static ParentScopeRef of(String value) {
        return new ParentScopeRef(value);
    }

    /**
     * Returns the exact opaque parent authority scope.
     *
     * @return the exact opaque parent authority scope
     */
    public String value() {
        return value;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ParentScopeRef that && value.equals(that.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return "ParentScopeRef[redacted]";
    }
}
