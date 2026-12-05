package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.material.*;
import java.util.Objects;

/**
 * Produced only after the Session authority joins an actual native receipt to its selected response.
 * @hidden
 */
public final class VerifiedAppliedApproval {
    private final PreparedOperation preparedCall;
    private final ApprovalFact approvalFact;
    private final CommandTrust submitTrust;
    private final CommandTrust approverTrust;
    private final NativeAdoptionEvidence adoptionEvidence;

    VerifiedAppliedApproval(PreparedOperation p, ApprovalFact a, CommandTrust submit, CommandTrust approver,
            NativeAdoptionEvidence nativeEvidence) {
        this.preparedCall = Objects.requireNonNull(p);
        this.approvalFact = Objects.requireNonNull(a);
        this.submitTrust = Objects.requireNonNull(submit);
        this.approverTrust = Objects.requireNonNull(approver);
        this.adoptionEvidence = Objects.requireNonNull(nativeEvidence);
    }

    /**
     * Returns the original prepared call joined to the applied approval.
     * @return the original prepared call joined to the applied approval
     */
    public PreparedCall preparedCall() {
        if (preparedCall instanceof PreparedCall original) return original;
        throw new IllegalStateException("Applied operation is not a PostgreSQL refund");
    }

    /** Original operation selected by the native approval authority, independent of current write permission. */
    public PreparedOperation preparedOperation() { return preparedCall; }

    /**
     * Returns the selected approval fact verified against the original native observation.
     * @return the selected approval fact verified against the original native observation
     */
    public ApprovalFact approvalFact() {
        return approvalFact;
    }

    /**
     * Returns the trust material retained for the original submitter.
     * @return the trust material retained for the original submitter
     */
    public CommandTrust submitTrust() {
        return submitTrust;
    }

    /**
     * Returns the trust material retained for the actor who supplied the applied response.
     * @return the trust material retained for the actor who supplied the applied response
     */
    public CommandTrust approverTrust() {
        return approverTrust;
    }

    /**
     * Returns the exact native adoption evidence proving which response was applied.
     * @return the exact native adoption evidence proving which response was applied
     */
    public NativeAdoptionEvidence adoptionEvidence() {
        return adoptionEvidence;
    }

    @Override
    public String toString() {
        return "VerifiedAppliedApproval[redacted]";
    }
}
