package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Original locked Inbox selection used for structural joins. Only its authority owner authenticates these values.
 * @hidden
 */
public record ApprovalBinding(InteractionRef interactionRef, long requestRevision, RunRef runRef, String sourceRef,
        String requestRef, String preparedCallRef, CommandRef responseCommandRef, String decisionRef, String waitId,
        long waitOccurrenceSequence, String nativeResultDigest) {
    /**
     * Validates the original Inbox, Run and Wait associations without acquiring their authority.
     *
     * @param interactionRef exact Interaction selected under the original Inbox lock
     * @param requestRevision positive revision of that retained request
     * @param runRef Run associated with the selected Interaction
     * @param sourceRef digest of the retained Interaction source
     * @param requestRef digest of the retained approval request
     * @param preparedCallRef digest of the exact prepared business call
     * @param responseCommandRef command that supplied the retained response
     * @param decisionRef digest of the retained approval decision
     * @param waitId native Wait identity selected for this Interaction
     * @param waitOccurrenceSequence positive occurrence sequence of that native Wait
     * @param nativeResultDigest digest of the committed native Wait result
     */
    public ApprovalBinding {
        Objects.requireNonNull(interactionRef);
        Objects.requireNonNull(runRef);
        Objects.requireNonNull(responseCommandRef);
        requestRevision = WireScalars.positiveCount(requestRevision, "requestRevision");
        sourceRef = WireScalars.digest(sourceRef, "sourceRef");
        requestRef = WireScalars.digest(requestRef, "requestRef");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        decisionRef = WireScalars.digest(decisionRef, "decisionRef");
        waitId = WireScalars.opaqueRef(waitId, "waitId");
        waitOccurrenceSequence = WireScalars.positiveCount(waitOccurrenceSequence, "waitOccurrenceSequence");
        nativeResultDigest = WireScalars.digest(nativeResultDigest, "nativeResultDigest");
    }

    @Override
    public String toString() {
        return "ApprovalBinding[redacted]";
    }
}
