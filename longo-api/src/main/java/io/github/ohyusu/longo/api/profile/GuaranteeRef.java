package io.github.ohyusu.longo.api.profile;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Versioned reference to a declared guarantee; the reference alone does not establish that the guarantee holds.
 */
public final class GuaranteeRef {
    private final String id;
    private final long version;

    private GuaranteeRef(String id, long version) {
        this.id = WireScalars.guaranteeId(id);
        this.version = WireScalars.positiveCount(version, "version");
    }

    /**
     * Creates the exact value without filling defaults or authenticating references.
     * @param id exact id value
     * @param version exact version value
     * @return immutable value
     */
    public static GuaranteeRef of(String id, long version) {
        return new GuaranteeRef(id, version);
    }

    /**
     * Returns the exact guarantee identifier without asserting that it is currently qualified.
     *
     * @return exact id value
     */
    public String id() {
        return id;
    }

    /**
     * Returns the declared version of the referenced guarantee.
     *
     * @return exact version value
     */
    public long version() {
        return version;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof GuaranteeRef that && id.equals(that.id) && version == that.version;
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, version);
    }

    @Override
    public String toString() {
        return "GuaranteeRef[redacted]";
    }
}
