package io.github.ohyusu.longo.governance.manifest;

/**
 * Raised before a governed run when executable bindings are not admitted.
 */
public final class ManifestViolationException extends RuntimeException {
    /**
     * Complete machine-readable verification report.
     */
    private final ManifestVerification verification;

    /**
     * @param verification non-empty fail-closed verification report
     */
    public ManifestViolationException(ManifestVerification verification) {
        super("Agent violates the application manifest: " + verification.problems());
        this.verification = verification;
    }

    /**
     * @return complete machine-readable verification report
     */
    public ManifestVerification verification() {
        return verification;
    }
}
