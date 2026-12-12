package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunFailure;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.appserver.runtime.CodeRunEvidenceProjection;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reconstructs review evidence for a Host process that exited after workspace mutation.
 */
final class ProductInterruptedRunEvidence {
    private ProductInterruptedRunEvidence() {
    }

    static void reconcile(ProductHostConfiguration configuration, ProductSessionStore sessions,
            ProductDeliveryRecoveryStore recoveries, ProductRunEvidenceStore evidence, SessionId sessionId,
            Path executionWorkspace) {
        var stopped = WorkspaceRunLeases.tryAcquireRunLease(executionWorkspace);
        if (stopped.isEmpty()) return;
        try (var lease = stopped.orElseThrow()) {
            var recovery = recoveries.read(sessionId);
            if (recovery.isEmpty()) return;
            var transcript = sessions.transcript(sessionId, -1, 0, 1);
            if (transcript.isEmpty() || transcript.orElseThrow().items().isEmpty()) return;
            var page = transcript.orElseThrow();
            var tail = page.items().get(page.items().size() - 1);
            if (evidence.exactRun(sessionId, tail.runId()).isPresent()) return;
            var input = sessions.committedRunInput(sessionId, tail.runId())
                    .orElseThrow(() -> new IllegalStateException("Interrupted Run is missing its exact committed USER input"));
            publish(configuration, evidence, sessionId, executionWorkspace, page.snapshotVersion(), tail.runId(),
                    tail.createdAt(), recovery.orElseThrow(), ProductCodeTask.taskBriefRevision(input.message().metadata()));
        }
    }

    static void publish(ProductHostConfiguration configuration, ProductRunEvidenceStore evidence, SessionId sessionId,
            Path executionWorkspace, long sessionVersion, RunId runId, Instant occurredAt,
            CodeDeliveryRecoveryState recovery, long taskBriefRevision) {
        CodeWorkspace.Builder builder =
                CodeWorkspace.builder(executionWorkspace).maximumCommandDuration(configuration.commandTimeout());
        configuration.artifactDirectory().ifPresent(builder::artifactDirectory);
        try (CodeWorkspace workspace = builder.build()) {
            if (!CodeAgentService.matchesDeliveryRecoveryWorkspace(workspace, recovery)) {
                // Keep the interrupted session and its checkpoint. Its diff cannot be reconstructed
                // from a different tree, but unrelated catalog entries are still readable.
                return;
            }
            CodeRunOutcome.ChangeSet changes = new CodeRunOutcome.ChangeSet(recovery.expectedFiles(), false);
            List<CodeWorkspaceDiffEntry> diff =
                    workspace.workspaceDiff(changes, recovery.originalFiles(), runId.value());
            AgentResult runtime = new AgentResult(runId, RunTermination.HOST_FAILURE, "", List.of(),
                    ModelUsage.unreported(), occurredAt, occurredAt,
                    Optional.of(
                            new RunFailure("runtime.host-exited",
                                    "The Java Product Host exited after committing workspace changes")),
                    Optional.empty());
            CodeRunOutcome outcome = new CodeRunOutcome(CodeRunOutcome.Status.PARTIAL,
                    "code.runtime-incomplete-with-changes",
                    "The task was interrupted after workspace changes were committed; review and recover explicitly",
                    runtime, changes,
                    new CodeRunOutcome.VerificationReport(true, CodeRunOutcome.VerificationRelation.NONE, "NONE", "", "",
                            recovery.expectedWorkspaceDigest(), List.of(), false, true, List.of()),
                    new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", List.of(), false), List.of());
            CodeSessionRunEvidence captured =
                    CodeRunEvidenceProjection.capture(sessionId, sessionVersion, outcome, diff, false);
            Map<String, Object> data = new LinkedHashMap<>(captured.data());
            data.put("taskBriefRevision", taskBriefRevision);
            evidence.write(new CodeSessionRunEvidence(captured.sessionId(), captured.sessionVersion(), captured.runId(),
                            captured.occurredAt(), captured.terminalType(), data, captured.diffEntries()),
                    workspace::readArtifact);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
