package io.github.ohyusu.longo.api.session;

import java.time.Instant;

/**
 * Closed public disclosure of an original prepared operation.
 *
 * <p>Approval targets {@link #preparedCallRef()}, never the digest of this view.
 * A value validates local shape only and grants neither disclosure nor execution authority.</p>
 */
public sealed interface PreparedOperationView permits PreparedCallView, PreparedWorkspaceView, PreparedBusinessView {
    /**
     * Returns the complete Interaction identity.
     *
     * @return original Interaction identity
     */
    InteractionRef interactionRef();

    /**
     * Returns the disclosed Interaction revision.
     *
     * @return positive original revision
     */
    long interactionRevision();

    /**
     * Returns the original private prepared material digest.
     *
     * @return original approval target
     */
    String preparedCallRef();

    /**
     * Returns the prepared operation expiry.
     *
     * @return exact microsecond expiry
     */
    Instant callExpiresAt();

    /**
     * Returns the approval deadline.
     *
     * @return deadline no later than the operation expiry
     */
    Instant approvalDeadline();
}
