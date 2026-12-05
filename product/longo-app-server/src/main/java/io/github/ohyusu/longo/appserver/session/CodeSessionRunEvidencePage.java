package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One newest-window page of terminal run evidence from a fixed Session snapshot.
 */
public record CodeSessionRunEvidencePage(SessionId sessionId, long snapshotVersion, long beforeVersion,
        List<CodeSessionRunEvidence> items, boolean hasMore, long nextBeforeVersion) {
    /**
     * Validates snapshot binding, ordering, and backward-page continuation.
     */
    public CodeSessionRunEvidencePage {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if (snapshotVersion < 0 || snapshotVersion > 9_007_199_254_740_991L
                || beforeVersion < (snapshotVersion == 0 ? 1 : 2) || beforeVersion > snapshotVersion + 1) {
            throw new IllegalArgumentException("run-evidence cursor is outside its Session snapshot");
        }
        items = List.copyOf(Objects.requireNonNull(items, "items"));
        if (items.size() > AppProtocolLimits.MAX_SESSION_RUN_EVIDENCE_ITEMS) {
            throw new IllegalArgumentException("run-evidence page exceeds its item bound");
        }
        long previous = 0;
        Set<RunKey> identities = new HashSet<>();
        for (CodeSessionRunEvidence item : items) {
            Objects.requireNonNull(item, "items item");
            if (!item.sessionId().equals(sessionId) || item.sessionVersion() <= previous
                    || item.sessionVersion() >= beforeVersion || !identities.add(new RunKey(item.runId().value()))) {
                throw new IllegalArgumentException("run evidence must be unique, ascending, and snapshot-bound");
            }
            previous = item.sessionVersion();
        }
        if (hasMore) {
            if (items.isEmpty() || nextBeforeVersion != items.get(0).sessionVersion()) {
                throw new IllegalArgumentException("continued evidence must point before its first item");
            }
        } else if (nextBeforeVersion != 0) {
            throw new IllegalArgumentException("complete evidence must use nextBeforeVersion zero");
        }
    }

    @Override
    public String toString() {
        return "CodeSessionRunEvidencePage[sessionId=" + sessionId + ", snapshotVersion=" + snapshotVersion
                + ", beforeVersion=" + beforeVersion + ", items=" + items.size() + ", hasMore=" + hasMore + ']';
    }

    private record RunKey(String value) {}
}
