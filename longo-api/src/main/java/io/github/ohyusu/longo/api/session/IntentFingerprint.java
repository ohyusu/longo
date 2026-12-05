package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Exact version and digest of a command's canonical intent.
 *
 * <p>This unstable first-party value validates the declared pair. It does not
 * encode a request, authenticate an actor or prove an admission. In particular,
 * an existing digest must never be relabelled with this version.</p>
 */
public final class IntentFingerprint {
    private static final String VERSION_ONE = "cfa.command-intent/1";
    private final String version;
    private final String digest;

    private IntentFingerprint(String version, String digest) {
        this.version = Objects.requireNonNull(version, "version");
        if (!VERSION_ONE.equals(version)) {
            throw new IllegalArgumentException("Unsupported intent fingerprint version");
        }
        this.digest = WireScalars.digest(digest, "digest");
    }

    /**
     * Creates the declared pair without deriving or verifying its digest.
     *
     * @param version exact supported intent version
     * @param digest digest produced by that version's canonical writer
     * @return immutable fingerprint declaration
     */
    public static IntentFingerprint of(String version, String digest) {
        return new IntentFingerprint(version, digest);
    }

    /**
     * Returns the exact intent version.
     *
     * @return the exact intent version
     */
    public String version() {
        return version;
    }

    /**
     * Returns the exact canonical-intent digest declaration.
     *
     * @return the exact canonical-intent digest declaration
     */
    public String digest() {
        return digest;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof IntentFingerprint that && version.equals(that.version) && digest.equals(that.digest);
    }

    @Override
    public int hashCode() {
        return Objects.hash(version, digest);
    }

    @Override
    public String toString() {
        return "IntentFingerprint[redacted]";
    }
}
