package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import java.util.*;

/** Trusted evidence projection for the existing Git boundary; evidence does not grant workspace access. */
@FunctionalInterface
public interface ProductDeliveryEvidenceSource {
    Optional<Evidence> exact(SessionId storageOwner,RunId evidenceIdentity);

    /** A frozen reviewed tree and its independent verification, not a fabricated Runtime terminal. */
    record Evidence(List<CodeWorkspaceDiffEntry> diffEntries,Optional<String> unavailableReason,
            String verificationKind,String commandDigest,String workspaceDigest) {
        public Evidence {
            diffEntries=List.copyOf(diffEntries);Objects.requireNonNull(unavailableReason);
            Objects.requireNonNull(verificationKind);Objects.requireNonNull(commandDigest);Objects.requireNonNull(workspaceDigest);
            if(diffEntries.size()>4096||diffEntries.stream().map(CodeWorkspaceDiffEntry::path).distinct().count()!=diffEntries.size())
                throw new IllegalArgumentException("Invalid reviewed diff");
            if(unavailableReason.isEmpty()&&(diffEntries.isEmpty()||verificationKind.isBlank()||verificationKind.length()>128
                    ||!commandDigest.matches("[a-f0-9]{64}")||!workspaceDigest.matches("[a-f0-9]{64}")))
                throw new IllegalArgumentException("Complete delivery evidence required");
        }
    }

    static ProductDeliveryEvidenceSource local(ProductRunEvidenceStore store){
        Objects.requireNonNull(store);
        return (session,run)->store.exactRun(session,run).map(ProductDeliveryEvidenceSource::localEvidence);
    }
    private static Evidence localEvidence(CodeSessionRunEvidence evidence){
        Optional<String> unavailable=Optional.empty();
        if(evidence.terminalType()!=CodeSessionRunEvidence.TerminalType.COMPLETED||!"COMPLETED".equals(evidence.data().get("status")))
            unavailable=Optional.of("Only a completed result can enter Product-owned Git delivery");
        else if(Boolean.TRUE.equals(evidence.data().get("changeEvidenceTruncated"))||evidence.diffEntries().isEmpty())
            unavailable=Optional.of("Git delivery requires complete non-empty changed-file evidence");
        Map<?,?> verification=evidence.data().get("verification") instanceof Map<?,?> value?value:Map.of();
        if(unavailable.isEmpty()&&(!Boolean.TRUE.equals(verification.get("admitted"))||!"CURRENT".equals(verification.get("relation"))
                ||!Boolean.TRUE.equals(verification.get("scopeComplete"))||!Boolean.TRUE.equals(verification.get("evidenceComplete"))))
            unavailable=Optional.of("Current complete verification must cover the reviewed changes before commit");
        String kind=text(verification,"kind"),command=text(verification,"commandDigest"),workspace=text(verification,"workspaceDigest");
        if(unavailable.isEmpty()&&(kind.isBlank()||kind.length()>128||!command.matches("[a-f0-9]{64}")||!workspace.matches("[a-f0-9]{64}")))
            unavailable=Optional.of("Verification evidence is incomplete");
        return new Evidence(evidence.diffEntries(),unavailable,kind,command,workspace);
    }
    private static String text(Map<?,?> value,String key){return value.get(key) instanceof String text?text:"";}
}
