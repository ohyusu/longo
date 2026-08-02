package com.alibaba.compileflow.agent.governance;

/** Raised before a governed run when executable bindings are not admitted. */
public final class ManifestViolationException extends RuntimeException {

    private final ManifestVerification verification;

    public ManifestViolationException(ManifestVerification verification) {
        super("Agent agent violates the application manifest: "
                + verification.problems());
        this.verification = verification;
    }

    public ManifestVerification verification() {
        return verification;
    }
}
