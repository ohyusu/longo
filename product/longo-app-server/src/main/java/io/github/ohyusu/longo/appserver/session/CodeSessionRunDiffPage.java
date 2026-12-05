package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.List;
import java.util.Objects;

/**
 * One immutable page of restart-safe Product Diff evidence for an exact run.
 */
public record CodeSessionRunDiffPage(SessionId sessionId, long sessionVersion, RunId runId, int cursor,
        List<CodeWorkspaceDiffEntry> entries, int nextCursor, int totalEntries, boolean truncated) {
    /**
     * Validates exact identity, bounded paging, and terminal cursor shape.
     */
    public CodeSessionRunDiffPage {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if (sessionVersion < 1 || sessionVersion > 9_007_199_254_740_991L) {
            throw new IllegalArgumentException("sessionVersion must be a positive safe integer");
        }
        runId = Objects.requireNonNull(runId, "runId");
        entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
        if (cursor < 0 || totalEntries < 0 || cursor > totalEntries || entries.size() > 256
                || cursor + entries.size() > totalEntries) {
            throw new IllegalArgumentException("Invalid Session run Diff page");
        }
        int end = cursor + entries.size();
        if (nextCursor == -1 ? end != totalEntries : nextCursor != end) {
            throw new IllegalArgumentException("Session run Diff cursor is not contiguous");
        }
        String previousPath = "";
        for (CodeWorkspaceDiffEntry entry : entries) {
            Objects.requireNonNull(entry, "entries item");
            if (!previousPath.isEmpty() && entry.path().compareTo(previousPath) <= 0) {
                throw new IllegalArgumentException("Session run Diff entries must be unique and ordered");
            }
            previousPath = entry.path();
        }
    }

    @Override
    public String toString() {
        return "CodeSessionRunDiffPage[sessionId=" + sessionId + ", sessionVersion=" + sessionVersion + ", runId="
                + runId + ", cursor=" + cursor + ", entries=" + entries.size() + ", totalEntries=" + totalEntries
                + ", truncated=" + truncated + ']';
    }
}
