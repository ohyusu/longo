package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeRetainedRuns;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.function.Consumer;

/**
 * Reads immutable terminal evidence after a retained execution has released its live workspace.
 */
final class RetainedRunDiffProjection {
    private RetainedRunDiffProjection() {
    }

    static AppProtocol.WorkspaceDiffResult read(CodeRetainedRuns host, AppServerRunContext context,
            AppProtocol.WorkspaceDiffParams params, Consumer<CodeWorkspaceDiffEntry> advertise) {
        synchronized (context.projection()) {
            context.projection().requireDiffSnapshot(params);
            if (params.cursor() > 0 && params.snapshotId().filter("terminal"::equals).isPresent()
                    && (!context.terminal() || !context.task().survivesTransportClose())) {
                throw new IllegalArgumentException("No retained workspace Diff snapshot");
            }
            return readBound(host, context, params, advertise);
        }
    }

    private static AppProtocol.WorkspaceDiffResult readBound(CodeRetainedRuns host, AppServerRunContext context,
            AppProtocol.WorkspaceDiffParams params, Consumer<CodeWorkspaceDiffEntry> advertise) {
        if (!context.terminal() || !context.task().survivesTransportClose()) {
            return context
                .projection()
                .diff(params.cursor(), params.maxEntries(), context.task().service()::workspaceDiffSnapshot);
        }
        var continuation = context.projection().retainedDiffContinuation(params.cursor(), params.maxEntries());
        if (continuation.isPresent()) {
            return continuation.orElseThrow();
        }
        SessionId session = SessionId.of(context.sessionId());
        RunId run = RunId.of(context.runId());
        var evidence = host
            .exactRunEvidence(session, run)
            .orElseThrow(() -> new IllegalStateException("Retained terminal Run evidence is unavailable"));
        if (!evidence.sessionId().equals(session) || !evidence.runId().equals(run)) {
            throw new IllegalStateException("CodeProductHost returned mismatched terminal Run evidence");
        }
        var page = host
            .sessionRunDiff(session, evidence.sessionVersion(), run, params.cursor(), params.maxEntries())
            .orElseThrow(() -> new IllegalStateException("Retained terminal Run Diff is unavailable"));
        if (!page.sessionId().equals(session) || !page.runId().equals(run)
                || page.sessionVersion() != evidence.sessionVersion() || page.cursor() != params.cursor()
                || page.entries().size() > params.maxEntries() || page.totalEntries() != evidence.diffEntries().size()
                || page.truncated() != Boolean.TRUE.equals(evidence.data().get("changeEvidenceTruncated"))
                || !page
            .entries()
            .equals(evidence.diffEntries().subList(page.cursor(), page.cursor() + page.entries().size()))) {
            throw new IllegalStateException("CodeProductHost returned conflicting terminal Run Diff");
        }
        page.entries().stream().filter(CodeWorkspaceDiffEntry::patchAvailable).forEach(advertise);
        return new AppProtocol.WorkspaceDiffResult(run.value(), page.cursor(),
                page
                    .entries()
                    .stream()
                    .map(entry -> new AppProtocol.DiffEntry(entry.path(), entry.baselineDigest(), entry.currentDigest(),
                            entry.additions(), entry.deletions(), entry.patchUri(), entry.patchDigest(),
                            entry.patchBytes(), entry.patchAvailable(), entry.unavailableReasonCode(),
                            entry.unavailableReason()))
                    .toList(), page.nextCursor(), page.totalEntries(), page.truncated());
    }
}
