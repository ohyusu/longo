package io.github.ohyusu.longo.appserver.runtime;

import org.assertj.core.api.Assertions;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunFailure;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CodeRunEvidenceProjectionTest {
    @Test
    void completedRuntimeWithUnverifiedChangesRemainsCompletedRuntimeEvidence() {
        String currentDigest = "b".repeat(64);
        Instant startedAt = Instant.parse("2026-08-31T08:00:00Z");
        AgentResult runtime = new AgentResult(RunId.of("run_partial_delivery"), RunTermination.COMPLETED,
                "Implemented the requested change; full verification is still required.", List.of(), ModelUsage.zero(),
                startedAt, startedAt.plusSeconds(2), Optional.empty(), Optional.empty());
        CodeRunOutcome outcome = new CodeRunOutcome(CodeRunOutcome.Status.PARTIAL, "code.verification-required",
                "The workspace changed but current verification does not cover every changed path", runtime,
                new CodeRunOutcome.ChangeSet(Map.of("index.html", currentDigest), false),
                new CodeRunOutcome.VerificationReport(true, CodeRunOutcome.VerificationRelation.NONE, "NONE", "", "",
                        "c".repeat(64), List.of(), false, true, List.of()),
                new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", List.of(), true), List.of());
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("index.html", "a".repeat(64), currentDigest, -1, -1, "",
                "", 0, false, CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED,
                "Authoritative patch artifact could not be retained");

        CodeSessionRunEvidence evidence =
                CodeRunEvidenceProjection.capture(SessionId.of("session_partial_delivery"), 1, outcome, List.of(diff),
                        true);

        assertThat(evidence.terminalType()).isEqualTo(CodeSessionRunEvidence.TerminalType.COMPLETED);
        assertThat(evidence.data())
            .containsEntry("status", "PARTIAL")
            .containsEntry("runtimeTermination", "COMPLETED")
            .containsEntry("reasonCode", "code.verification-required");
    }

    @Test
    void projectsRejectedVerificationAttemptsWithoutPromotingThemToDeliveryEvidence() {
        Instant startedAt = Instant.parse("2026-09-20T08:00:00Z");
        AgentResult runtime = new AgentResult(RunId.of("run_rejected_verification"), RunTermination.COMPLETED,
                "The change is applied, but verification is incomplete.", List.of(), ModelUsage.zero(), startedAt,
                startedAt.plusSeconds(2), Optional.empty(), Optional.empty());
        CodeRunOutcome.VerificationAttempt attempt = new CodeRunOutcome.VerificationAttempt("verify",
                "mvn test --fail-never", false, CodeRunOutcome.VerificationAttemptOutcome.NOT_ACCEPTED, 0, 125, "MAVEN",
                "a".repeat(64), "VALIDATION_FAILURE_IGNORED",
                "Maven fail-never mode cannot establish that validation succeeded", List.of());
        CodeRunOutcome outcome = new CodeRunOutcome(CodeRunOutcome.Status.PARTIAL, "code.verification-required",
                "The workspace changed but current verification does not cover every changed path", runtime,
                new CodeRunOutcome.ChangeSet(Map.of("Verify.java", "b".repeat(64)), false),
                new CodeRunOutcome.VerificationReport(true, CodeRunOutcome.VerificationRelation.NONE, "NONE", "", "",
                        "c".repeat(64), List.of(), false, true, List.of(attempt)),
                new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", List.of(), true), List.of());

        Map<String, Object> terminal = CodeRunEvidenceProjection.terminalData(outcome, true);

        assertThat(terminal.get("verification")).isInstanceOf(Map.class);
        Map<?, ?> verification = (Map<?, ?>) terminal.get("verification");
        assertThat(verification.get("attempts")).isInstanceOf(List.class);
        List<?> attempts = (List<?>) verification.get("attempts");
        assertThat(attempts).hasSize(1);
        assertThat(attempts.get(0)).isInstanceOf(Map.class);
        Map<?, ?> projected = (Map<?, ?>) attempts.get(0);
        assertThat(projected.get("outcome")).isEqualTo("NOT_ACCEPTED");
        assertThat(projected.get("exitCodeKnown")).isEqualTo(true);
        assertThat(projected.get("exitCode")).isEqualTo(0);
        assertThat(projected.get("reasonCode")).isEqualTo("VALIDATION_FAILURE_IGNORED");
        assertThat(projected.get("explanation")).isEqualTo(
                "Maven fail-never mode cannot establish that validation succeeded");
    }

    @Test
    void projectsCommandOutputWithItsExactProducingToolCall() {
        Instant startedAt = Instant.parse("2026-09-20T08:00:00Z");
        AgentResult runtime = new AgentResult(RunId.of("run_command_output"), RunTermination.MODEL_FAILURE, "",
                List.of(), ModelUsage.zero(), startedAt, startedAt.plusSeconds(2),
                Optional.of(new RunFailure("MODEL_FAILURE", "The model stopped after the command")), Optional.empty());
        CodeRunOutcome.ArtifactEvidence output = new CodeRunOutcome.ArtifactEvidence("artifact:"
                + "//0123456789abcdef0123456789abcdef", "stdout", "compile-command", "d".repeat(64), 42, false);
        CodeRunOutcome outcome = new CodeRunOutcome(CodeRunOutcome.Status.FAILED, "code.runtime-incomplete",
                "The Runtime stopped after retaining command output", runtime,
                new CodeRunOutcome.ChangeSet(Map.of(), false),
                new CodeRunOutcome.VerificationReport(false, CodeRunOutcome.VerificationRelation.NONE, "NONE", "", "",
                        "c".repeat(64), List.of(), true, true, List.of()),
                new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", List.of(), true), List.of(output));

        Map<String, Object> terminal = CodeRunEvidenceProjection.terminalData(outcome, true);

        assertThat(terminal.get("artifacts")).isInstanceOf(List.class);
        List<?> artifacts = (List<?>) terminal.get("artifacts");
        assertThat(artifacts).hasSize(1);
        assertThat(artifacts.get(0)).isInstanceOf(Map.class);
        Map<?, ?> projected = (Map<?, ?>) artifacts.get(0);
        assertThat(projected.get("stream")).isEqualTo("stdout");
        assertThat(projected.get("toolCallId")).isEqualTo("compile-command");
    }

    @Test
    void retainsExactRunPresentationWithoutAllowingItToReplaceTerminalTruth() {
        String currentDigest = "b".repeat(64);
        Instant startedAt = Instant.parse("2026-08-31T08:00:00Z");
        AgentResult runtime = new AgentResult(RunId.of("run_profile_evidence"), RunTermination.MODEL_FAILURE, "",
                List.of(), ModelUsage.zero(), startedAt, startedAt.plusSeconds(2),
                Optional.of(new RunFailure("OPENAI_HTTP_401", "The Provider rejected the credential")), Optional.empty());
        CodeRunOutcome outcome = new CodeRunOutcome(CodeRunOutcome.Status.FAILED, "code.runtime-incomplete",
                "The Provider rejected the request", runtime,
                new CodeRunOutcome.ChangeSet(Map.of("index.html", currentDigest), false),
                new CodeRunOutcome.VerificationReport(false, CodeRunOutcome.VerificationRelation.NONE, "NONE", "", "",
                        currentDigest, List.of(), true, true, List.of()),
                new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", List.of(), true), List.of());
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("index.html", "a".repeat(64), currentDigest, -1, -1, "",
                "", 0, false, CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED,
                "Authoritative patch artifact could not be retained");

        CodeSessionRunEvidence evidence = CodeRunEvidenceProjection.capture(SessionId.of("session_profile_evidence"), 1,
                outcome, List.of(diff), true, Map.of(),
                Map.of("provider", "openai-compatible", "model", "vendor-chat", "reasoningEffort", ""));

        assertThat(evidence.data())
            .containsEntry("provider", "openai-compatible")
            .containsEntry("model", "vendor-chat")
            .containsEntry("reasoningEffort", "");
        Assertions
            .assertThatThrownBy(() -> CodeRunEvidenceProjection.terminalData(outcome, true, Map.of(),
                    Map.of("status", "COMPLETED")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("cannot replace terminal field");
    }
}
