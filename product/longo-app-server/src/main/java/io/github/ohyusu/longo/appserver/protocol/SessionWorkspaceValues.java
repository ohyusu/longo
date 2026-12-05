package io.github.ohyusu.longo.appserver.protocol;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocol.*;
import static io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol.*;

/** Identity and state joins for the closed public Session workspace projection. */
final class SessionWorkspaceValues {
    private SessionWorkspaceValues() {}
    static void reference(String value) { WireScalars.digest(value,"reviewRef"); }
    static String optionalReference(String value,String name) {
        Objects.requireNonNull(value);if(!value.isEmpty()) WireScalars.opaqueRef(value,name);return value;
    }
    static void fileDigest(String value) {
        if(!"absent".equals(value)) AppProtocolValues.sha256(value,"fileDigest");
    }
    static void target(String scope,String sessionId,String reviewRef,List<SessionDeliveryReceipt> receipts,
            GitTargetHandoff handoff,GitTargetVerification verification,boolean complete) {
        Objects.requireNonNull(handoff);Objects.requireNonNull(verification);
        if(receipts.size()>1||receipts.stream().anyMatch(value->!value.scope().equals(scope)
                ||!value.sessionId().equals(sessionId)||!value.reviewRef().equals(reviewRef))) throw invalid();
        // This Session seam is the Managed workspace handoff, never a Local terminal projection.
        if(handoff.kind()!=GitDeliveryTargetKind.MANAGED||verification.status()==GitTargetVerificationStatus.NOT_REQUIRED) throw invalid();
        if(handoff.status()==GitTargetHandoffStatus.CONFIRMED&&(receipts.size()!=1
                ||!handoff.observedHeadOid().equals(receipts.get(0).commitOid())
                ||!handoff.observedTreeOid().equals(receipts.get(0).treeOid()))) throw invalid();
        boolean attempted=verification.status()!=GitTargetVerificationStatus.NOT_STARTED
                &&verification.status()!=GitTargetVerificationStatus.UNAVAILABLE;
        if(attempted&&(handoff.status()!=GitTargetHandoffStatus.CONFIRMED&&handoff.status()!=GitTargetHandoffStatus.UNKNOWN
                ||receipts.size()!=1||!verification.targetTreeOid().equals(receipts.get(0).treeOid()))) throw invalid();
        boolean derived=receipts.size()==1&&handoff.status()==GitTargetHandoffStatus.CONFIRMED
                &&verification.status()==GitTargetVerificationStatus.PASSED;
        if(derived!=complete) throw invalid();
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid public Session delivery association"); }
}
