package io.github.ohyusu.longo.code;

/**
 * Product-owned prompt arm for verification-evidence guidance.
 */
public enum CodeVerificationGuidance {
    ACCEPTED_EVIDENCE("accepted-evidence-v1"),
    PRODUCT_SCOPE("product-scope-v2"),
    EVIDENCE_CONVERGENCE("evidence-convergence-v3"),
    EVIDENCE_CONVERGENCE_STRICT("evidence-convergence-v4");
    private final String id;

    CodeVerificationGuidance(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }
}
