package io.github.ohyusu.longo.appserver.session;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CodeSessionSummaryTest {
    @Test
    void incompleteRunEvidenceOverridesAnAssistantTailHeuristic() {
        CodeSessionSummary structural = new CodeSessionSummary(SessionId.of("interrupted-session"),
                "Resume interrupted work", Instant.parse("2026-08-23T10:00:00Z"), 2, "deepseek", "deepseek-v4-flash",
                "high", 8_192, CodeSessionCompletion.COMPLETED, CodeSessionContinuation.NORMAL, Optional.empty(), 0,
                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL);

        CodeSessionSummary projected = structural.withTaskOutcome(CodeTaskOutcome.INCOMPLETE);

        assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.INCOMPLETE);
    }

    @Test
    void unknownRunEvidenceRequiresReconciliationAfterAnApparentlyCompleteTail() {
        CodeSessionSummary structural = new CodeSessionSummary(SessionId.of("unknown-session"), "Push changes",
                Instant.parse("2026-08-23T09:00:00Z"), 2, "deepseek", "deepseek-v4-flash", "high", 8_192,
                CodeSessionCompletion.COMPLETED, CodeSessionContinuation.NORMAL, Optional.empty(), 0,
                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL);

        CodeSessionSummary projected = structural.withTaskOutcome(CodeTaskOutcome.UNKNOWN);

        assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.UNKNOWN);
    }

    @Test
    void unknownDeliveryDoesNotReopenAKnownCompletedRuntime() {
        CodeSessionSummary completed = new CodeSessionSummary(SessionId.of("delivery-unknown-session"),
                "Confirm delivery", Instant.parse("2026-08-23T09:00:00Z"), 2, "deepseek", "deepseek-v4-flash",
                "high", 8_192, CodeSessionCompletion.COMPLETED, CodeSessionContinuation.NORMAL, Optional.empty(), 0,
                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL);

        CodeSessionSummary projected = completed.withTaskOutcome(CodeTaskOutcome.UNKNOWN, true);

        assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.COMPLETED);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.NORMAL);
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.UNKNOWN);
        assertThat(completed.withTaskOutcome(CodeTaskOutcome.UNKNOWN, false).continuation())
            .isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
    }

    @Test
    void runtimeCompletionDoesNotErasePersistedRecoveryRequirements() {
        CodeSessionSummary incomplete = new CodeSessionSummary(SessionId.of("recovery-session"), "Recover work",
                Instant.parse("2026-08-23T09:00:00Z"), 2, "deepseek", "deepseek-v4-flash", "high", 8_192,
                CodeSessionCompletion.INCOMPLETE, CodeSessionContinuation.RECOVERY_REQUIRED, Optional.empty(), 0,
                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL);

        CodeSessionSummary projected = incomplete.withTaskOutcome(CodeTaskOutcome.UNKNOWN, true);

        assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.UNKNOWN);
    }

    @Test
    void cancelledRunEvidenceRemainsRecoverableAfterAnApparentlyCompleteTail() {
        CodeSessionSummary structural = new CodeSessionSummary(SessionId.of("cancelled-session"), "Stopped work",
                Instant.parse("2026-08-23T09:00:00Z"), 2, "deepseek", "deepseek-v4-flash", "high", 8_192,
                CodeSessionCompletion.COMPLETED, CodeSessionContinuation.NORMAL, Optional.empty(), 0,
                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL);

        CodeSessionSummary projected = structural.withTaskOutcome(CodeTaskOutcome.CANCELLED);

        assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.CANCELLED);
    }

    @Test
    void terminalTaskEvidenceDoesNotRewritePersistedContinuation() {
        CodeSessionSummary completed = new CodeSessionSummary(SessionId.of("completed-session"), "Completed work",
                Instant.parse("2026-08-23T10:00:00Z"), 2, "deepseek", "deepseek-v4-flash", "high", 8_192,
                CodeSessionCompletion.COMPLETED, CodeSessionContinuation.NORMAL, Optional.empty(), 0,
                CodeTaskOutcome.UNAVAILABLE, CodeExecutionEnvironmentKind.LOCAL);

        CodeSessionSummary projected = completed.withTaskOutcome(CodeTaskOutcome.CHANGES_READY);

        assertThat(projected.completion()).isEqualTo(CodeSessionCompletion.COMPLETED);
        assertThat(projected.continuation()).isEqualTo(CodeSessionContinuation.NORMAL);
        assertThat(projected.taskOutcome()).isEqualTo(CodeTaskOutcome.CHANGES_READY);
    }
}
