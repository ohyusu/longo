package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.session.*;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.delivery.ProductWorkspaceRevertService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ProductTaskOutcomeProjectionTest {
    @Test
    void unknownDeliveryKeepsTheCompletedSessionBoundary() {
        var summary = summary();
        var projected = ProductTaskOutcomeProjection.withTaskOutcome(summary,
                evidence(summary, "COMPLETED"), Set.of(), Set.of());

        assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.COMPLETED);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.NORMAL);
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.UNKNOWN);
    }

    @Test
    void unknownRuntimeOutcomeStillRequiresOriginalRecovery() {
        for (String termination : List.of("MODEL_OUTCOME_UNKNOWN", "TOOL_OUTCOME_UNKNOWN")) {
            var summary = summary();
            var projected = ProductTaskOutcomeProjection.withTaskOutcome(summary,
                    evidence(summary, termination), Set.of(), Set.of());

            assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
            assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
            assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.UNKNOWN);
        }
    }

    @Test
    void revertingFilesDoesNotTurnAnUnknownRuntimeResultIntoANormalContinuation() {
        var summary = summary();
        var evidence = evidence(summary, "MODEL_OUTCOME_UNKNOWN");
        var revert = new ProductWorkspaceRevertService.RevertedRun(summary.sessionId(), evidence.runId());
        var projected = ProductTaskOutcomeProjection.withTaskOutcome(summary, evidence, Set.of(), Set.of(revert));
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.REVERTED);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
    }

    private static CodeSessionSummary summary() {
        return new CodeSessionSummary(SessionId.of("delivery-session"), "Review delivery",
                Instant.parse("2026-08-23T10:00:00Z"), 2, "openai", "fixture-model", "", 8_192,
                CodeSessionCompletion.COMPLETED, CodeSessionContinuation.NORMAL, Optional.empty(), 0,
                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL);
    }

    private static CodeSessionRunEvidence evidence(CodeSessionSummary summary, String termination) {
        return new CodeSessionRunEvidence(summary.sessionId(), 2, RunId.of("original-run"),
                Instant.parse("2026-08-23T10:00:00Z"),
                termination.equals("COMPLETED") ? CodeSessionRunEvidence.TerminalType.COMPLETED
                        : CodeSessionRunEvidence.TerminalType.FAILED,
                Map.of("status", "UNKNOWN", "runtimeTermination", termination,
                        "changeCount", 0, "changeEvidenceTruncated", false), List.of());
    }
}
