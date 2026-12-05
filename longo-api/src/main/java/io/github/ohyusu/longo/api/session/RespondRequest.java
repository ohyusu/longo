package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Optional;

/**
 * Exact original PreparedCall decision; accepting this command does not mean approval has been adopted.
 */
public final class RespondRequest {
    /**
     * Selects the response to the exact observed interaction revision.
     */
    public enum Decision {
        /** Requests approval of the referenced original PreparedCall. */ APPROVE,
        /** Requests rejection with an explicit opaque reason code. */ REJECT
    }

    private final long expectedRevision;
    private final Decision decision;
    private final Optional<String> preparedCallRef;
    private final Optional<String> reasonCode;

    private RespondRequest(long revision, Decision decision, Optional<String> ref, Optional<String> reason) {
        this.expectedRevision = WireScalars.positiveCount(revision, "expectedRevision");
        this.decision = decision;
        this.preparedCallRef = ref;
        this.reasonCode = reason;
    }

    /**
     * Creates an approval intent bound to the exact original PreparedCall digest.
     *
     * <p>Command acceptance does not prove that the approval was adopted or that the
     * prepared business effect ran.</p>
     *
     * @param revision positive interaction revision expected by this response
     * @param preparedCallRef digest identity of the exact PreparedCall being approved
     * @return immutable approval request
     */
    public static RespondRequest approve(long revision, String preparedCallRef) {
        return new RespondRequest(revision, Decision.APPROVE,
                Optional.of(WireScalars.digest(preparedCallRef, "preparedCallRef")), Optional.empty());
    }

    /**
     * Creates a rejection intent conditional on the observed interaction revision.
     *
     * @param revision positive interaction revision expected by this response
     * @param reasonCode opaque explanation for rejecting the proposed call
     * @return immutable rejection request
     */
    public static RespondRequest reject(long revision, String reasonCode) {
        return new RespondRequest(revision, Decision.REJECT, Optional.empty(),
                Optional.of(WireScalars.opaqueRef(reasonCode, "reasonCode")));
    }

    /**
     * Returns the interaction revision against which the decision is conditional.
     *
     * @return positive expected revision
     */
    public long expectedRevision() {
        return expectedRevision;
    }

    /**
     * Returns the requested decision; this value is not an adoption receipt.
     *
     * @return approval or rejection intent
     */
    public Decision decision() {
        return decision;
    }

    /**
     * Returns the explanation attached to a rejection.
     *
     * @return reason code for rejection, otherwise empty
     */
    public Optional<String> reasonCode() {
        return reasonCode;
    }

    /**
     * Returns the exact PreparedCall identity attached to an approval.
     *
     * @return PreparedCall digest for approval, otherwise empty
     */
    public Optional<String> preparedCallRef() {
        return preparedCallRef;
    }

    @Override
    public String toString() {
        return "RespondRequest[redacted]";
    }
}
