package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidencePage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunDiffPage;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.List;
import java.util.Optional;

/**
 * Access to existing run attachments and immutable run evidence; never starts a new run.
 */
public interface CodeRetainedRuns {
    default List<RunId> retainedRunIds() {
        return List.of();
    }

    default Optional<SessionId> retainedRunSession(RunId runId) {
        return Optional.empty();
    }

    default Optional<CodeRetainedRun> retainedRun(RunId runId,
            ApprovalProvider approvals,
            CodeQuestionProvider questions) {
        return Optional.empty();
    }

    /**
     * Reads terminal product evidence from one fixed committed Session snapshot.
     */
    default Optional<CodeSessionRunEvidencePage> sessionRunEvidence(SessionId sessionId, long snapshotVersion,
            long beforeVersion, int maxItems) {
        return Optional.empty();
    }

    /**
     * Reads immutable terminal evidence for one exact occurrence without scanning Session history.
     */
    default Optional<CodeSessionRunEvidence> exactRunEvidence(
            SessionId sessionId, RunId runId) {
        return Optional.empty();
    }

    /**
     * Reads one bounded Diff page for an exact restart-safe Session run.
     */
    default Optional<CodeSessionRunDiffPage> sessionRunDiff(SessionId sessionId, long sessionVersion,
            RunId runId, int cursor, int maxEntries) {
        return Optional.empty();
    }

    /**
     * Reads one artifact previously advertised by restart-safe Session run
     * evidence. The caller supplies the exact digest and size from that same
     * immutable evidence record; generic factories do not expose cold
     * artifacts.
     */
    default Optional<CodeArtifactPage> sessionRunArtifact(String uri,
            String digest, long totalBytes, long offset, int maxBytes) {
        return Optional.empty();
    }
}
