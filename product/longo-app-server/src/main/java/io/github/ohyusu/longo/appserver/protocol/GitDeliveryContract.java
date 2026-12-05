package io.github.ohyusu.longo.appserver.protocol;

import java.util.List;
import java.util.Objects;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocol.*;

/** Shared invariant for preview and commit results, independent of their wire record layout. */
final class GitDeliveryContract {
    private GitDeliveryContract() {}

    static void validate(List<GitCommitReceipt> receipts, GitTargetHandoff handoff,
            GitTargetVerification verification, boolean deliveryComplete) {
        Objects.requireNonNull(handoff, "targetHandoff"); Objects.requireNonNull(verification, "targetVerification");
        boolean local = handoff.kind() == GitDeliveryTargetKind.LOCAL;
        if (local != (verification.status() == GitTargetVerificationStatus.NOT_REQUIRED))
            throw new IllegalArgumentException("Target routing and verification requirement differ");
        if (handoff.status() == GitTargetHandoffStatus.CONFIRMED) {
            if (receipts.size() != 1 || !handoff.observedHeadOid().equals(receipts.get(0).commitOid())
                    || !handoff.observedTreeOid().equals(receipts.get(0).treeOid()))
                throw new IllegalArgumentException("Target handoff differs from original commit receipt");
        }
        boolean attempted = verification.status() != GitTargetVerificationStatus.NOT_REQUIRED
                && verification.status() != GitTargetVerificationStatus.NOT_STARTED
                && verification.status() != GitTargetVerificationStatus.UNAVAILABLE;
        if (attempted && (handoff.status() != GitTargetHandoffStatus.CONFIRMED
                && handoff.status() != GitTargetHandoffStatus.UNKNOWN || receipts.size() != 1
                || !verification.targetTreeOid().equals(receipts.get(0).treeOid())))
            throw new IllegalArgumentException("Target verification is not bound to the original receipt tree");
        boolean derived = receipts.size() == 1 && (local || handoff.status() == GitTargetHandoffStatus.CONFIRMED
                && verification.status() == GitTargetVerificationStatus.PASSED);
        if (derived != deliveryComplete) throw new IllegalArgumentException("Delivery completion must be derived from exact Git and verification facts");
    }
}
