package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import io.github.ohyusu.longo.appserver.task.CodeRetainedRuns;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Creates one transport observer without admitting another execution.
 * The Runtime owns its restoration claim, publication, and retirement.
 */
final class RetainedRunProjection {
    private RetainedRunProjection() {
    }

    static Optional<AppServerRunContext> restore(CodeRetainedRuns host, RunId runId,
            AppProtocol.ClientCapabilities capabilities, SessionApprovalGrants grants, ProtocolTransport.Writer writer,
            Runnable terminal, Consumer<CodeApprovalReceipt> approvalReceipts, FailedRestoreCleanup failedRestore) {
        var session = host.retainedRunSession(runId);
        if (session.isEmpty()) {
            return Optional.empty();
        }
        ApprovalBroker approvals =
                new ApprovalBroker(capabilities.approvalRequests(), grants, session.orElseThrow().value());
        QuestionBroker questions = new QuestionBroker(capabilities.questionRequests(), Clock.systemUTC());
        CodeTask task = null;
        try {
            var retained = host.retainedRun(runId, approvals, questions);
            if (retained.isEmpty()) {
                approvals.close();
                questions.close();
                return Optional.empty();
            }
            var value = retained.orElseThrow();
            task = value.task();
            if (!value.sessionId().equals(session.orElseThrow())) {
                throw new IllegalStateException("Retained Run Session changed during observer attachment");
            }
            RunEventProjector projection = new RunEventProjector(value.run(), value.sessionId().value(),
                    capabilities.assistantDeltas(), approvals, questions, approvalReceipts,
                    Objects.requireNonNull(writer), value.inputId(), ignored -> terminal.run(),
                    task::providerUsageDetails, task.runPresentationDetails());
            return Optional.of(
                    new AppServerRunContext(value.sessionId().value(), value.intent(), task, approvals,
                            questions, value.run(), projection));
        } catch (RuntimeException | Error failure) {
            if (task != null) {
                // Ownership has left the Host even if validation or projector construction failed.
                // The Runtime preserves the shutdown ACK boundary and tracks actual resource release.
                try {
                    failedRestore.close(task, approvals, questions);
                } catch (Throwable cleanupFailure) {
                    if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
                }
            } else {
                for (Runnable close : List.<Runnable>of(approvals::close, questions::close)) {
                    try {
                        close.run();
                    } catch (Throwable cleanupFailure) {
                        if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
                    }
                }
            }
            throw failure;
        }
    }

    @FunctionalInterface
    interface FailedRestoreCleanup {
        void close(CodeTask task, ApprovalBroker approvals, QuestionBroker questions);
    }
}
