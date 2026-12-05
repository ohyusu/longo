package io.github.ohyusu.longo.harness.step;

import java.util.Objects;
import java.util.Optional;

/**
 * Stable identity, executable-semantics revision and optional SHA-256 artifact evidence.
 *
 * <p>A contribution MUST publish a different {@link #revision()} (or be installed in a new Host
 * runtime generation) whenever executable semantics can change without a corresponding dynamic
 * value appearing in the Step snapshot. Reusing one id/revision for different native handlers is
 * an identity-contract violation; the Harness deliberately does not hash Java object identity or
 * bytecode.</p>
 *
 * @param id stable contribution identity
 * @param revision immutable executable-semantics revision
 * @param artifactDigest optional Host-computed artifact SHA-256
 */
public record ContributionIdentity(String id, String revision, Optional<String> artifactDigest) {
    /**
     * Validates bounded contribution evidence.
     *
     * @param id stable contribution identity
     * @param revision immutable executable-semantics revision
     * @param artifactDigest optional Host-computed artifact SHA-256
     */
    public ContributionIdentity {
        id = text(id, "id", 256);
        revision = text(revision, "revision", 256);
        artifactDigest = Objects
            .requireNonNull(artifactDigest, "artifactDigest")
            .map(value -> digest(value, "artifactDigest"));
    }

    /**
     * Creates an executable-semantics identity without claiming artifact evidence.
     *
     * @param id stable contribution identity
     * @param revision immutable executable-semantics revision
     * @return identity without artifact evidence
     */
    public static ContributionIdentity of(String id, String revision) {
        return new ContributionIdentity(id, revision, Optional.empty());
    }

    private static String text(String value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(name + " must be non-blank and at most " + maxLength + " characters");
        }
        return value;
    }

    private static String digest(String value, String name) {
        String exact = Objects.requireNonNull(value, name);
        if (!exact.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a lowercase SHA-256 value");
        }
        return exact;
    }
}
