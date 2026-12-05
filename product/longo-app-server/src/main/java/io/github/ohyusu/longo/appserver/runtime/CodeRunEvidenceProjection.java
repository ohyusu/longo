package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.runtime.RunFailure;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One shared Java projection for live and restart-restored terminal evidence.
 */
public final class CodeRunEvidenceProjection {
    private static final int FINAL_TEXT_CHUNK_CHARACTERS = 48 * 1_024;

    private CodeRunEvidenceProjection() {
    }

    /**
     * Captures one Product-owned terminal record after its Session commit.
     */
    public static CodeSessionRunEvidence capture(SessionId sessionId, long sessionVersion, CodeRunOutcome outcome,
            List<CodeWorkspaceDiffEntry> diffEntries, boolean eventProjectionComplete) {
        return capture(sessionId, sessionVersion, outcome, diffEntries, eventProjectionComplete, Map.of());
    }

    /**
     * Captures one terminal record with Product-owned Provider usage details.
     * Runtime totals remain authoritative and cannot be replaced by extensions.
     */
    public static CodeSessionRunEvidence capture(SessionId sessionId, long sessionVersion, CodeRunOutcome outcome,
            List<CodeWorkspaceDiffEntry> diffEntries, boolean eventProjectionComplete,
            Map<String, Object> providerUsageDetails) {
        return capture(sessionId, sessionVersion, outcome, diffEntries, eventProjectionComplete, providerUsageDetails,
                Map.of());
    }

    /**
     * Captures one terminal record with the immutable Product presentation facts
     * admitted for this exact Run.
     */
    public static CodeSessionRunEvidence capture(SessionId sessionId, long sessionVersion, CodeRunOutcome outcome,
            List<CodeWorkspaceDiffEntry> diffEntries, boolean eventProjectionComplete,
            Map<String, Object> providerUsageDetails, Map<String, Object> runPresentationDetails) {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(providerUsageDetails, "providerUsageDetails");
        Objects.requireNonNull(runPresentationDetails, "runPresentationDetails");
        CodeSessionRunEvidence.TerminalType terminalType = outcome.runtimeResult().termination() == RunTermination.COMPLETED
                ? CodeSessionRunEvidence.TerminalType.COMPLETED
                : CodeSessionRunEvidence.TerminalType.FAILED;
        return new CodeSessionRunEvidence(sessionId, sessionVersion, outcome.runtimeResult().runId(),
                outcome.runtimeResult().finishedAt(), terminalType,
                terminalData(outcome, eventProjectionComplete, providerUsageDetails, runPresentationDetails),
                diffEntries);
    }

    /**
     * Projects the exact terminal payload used by both live events and cold hydration.
     */
    public static Map<String, Object> terminalData(CodeRunOutcome value, boolean eventProjectionComplete) {
        return terminalData(value, eventProjectionComplete, Map.of());
    }

    /**
     * Projects terminal data with Product-owned, content-free Provider usage
     * facts. Runtime totals remain authoritative and cannot be replaced.
     */
    public static Map<String, Object> terminalData(CodeRunOutcome value, boolean eventProjectionComplete,
            Map<String, Object> providerUsageDetails) {
        return terminalData(value, eventProjectionComplete, providerUsageDetails, Map.of());
    }

    /**
     * Projects terminal data with immutable Product presentation facts frozen at
     * Run admission. Supplemental facts cannot replace terminal truth.
     */
    public static Map<String, Object> terminalData(CodeRunOutcome value, boolean eventProjectionComplete,
            Map<String, Object> providerUsageDetails, Map<String, Object> runPresentationDetails) {
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(runPresentationDetails, "runPresentationDetails");
        String text = value.runtimeResult().text();
        Map<String, Object> verification = new LinkedHashMap<>();
        verification.put("required", value.verification().required());
        verification.put("relation", value.verification().relation().name());
        verification.put("kind", value.verification().kind());
        verification.put("commandDigest", value.verification().commandDigest());
        verification.put("workspaceDigest", value.verification().workspaceDigest());
        verification.put("currentWorkspaceDigest", value.verification().currentWorkspaceDigest());
        verification.put("scopeComplete", value.verification().scopeComplete());
        verification.put("evidenceComplete", value.verification().evidenceComplete());
        verification.put("admitted", value.verification().admitted());
        List<Map<String, Object>> verificationAttempts = new ArrayList<>();
        value.verification().attempts().forEach(attempt -> {
            Map<String, Object> occurrence = new LinkedHashMap<>();
            occurrence.put("toolCallId", attempt.toolCallId());
            occurrence.put("command", attempt.command());
            occurrence.put("commandTruncated", attempt.commandTruncated());
            occurrence.put("outcome", attempt.outcome().name());
            occurrence.put("exitCodeKnown", attempt.exitCode() != null);
            occurrence.put("exitCode", attempt.exitCode() == null ? 0 : attempt.exitCode());
            occurrence.put("durationMillis", attempt.durationMillis());
            occurrence.put("kind", attempt.kind());
            occurrence.put("commandDigest", attempt.commandDigest());
            occurrence.put("reasonCode", attempt.reasonCode());
            occurrence.put("explanation", attempt.explanation());
            occurrence.put("artifactUris", attempt.artifactUris());
            verificationAttempts.add(Map.copyOf(occurrence));
        });
        verification.put("attempts", List.copyOf(verificationAttempts));

        Map<String, Object> execution = new LinkedHashMap<>();
        execution.put("workspaceAuthority", value.execution().workspaceAuthority());
        execution.put("commandOccurrences", value.execution().commandOccurrences());
        execution.put("complete", value.execution().complete());

        List<Map<String, Object>> references = new ArrayList<>();
        value
            .artifacts()
            .stream()
            .sorted(Comparator.comparing(CodeRunOutcome.ArtifactEvidence::uri))
            .forEach(artifact -> references.add(Map.of("uri", artifact.uri(), "stream", artifact.stream(), "toolCallId",
                    artifact.toolCallId(), "digest", artifact.digest(), "sizeBytes", artifact.sizeBytes(), "truncated",
                    artifact.truncated())));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", value.status().name());
        data.put("reasonCode", value.reasonCode());
        data.put("explanation", value.explanation());
        data.put("runtimeTermination", value.runtimeResult().termination().name());
        data.put("runtimeReasonCode",
                value
                    .runtimeResult()
                    .terminalFailure()
                    .map(RunFailure::reasonCode)
                    .orElse(""));
        data.put("runtimeReason",
                value.runtimeResult().terminalFailure().map(
                        RunFailure::reason).orElse(""));
        data.put("eventProjectionComplete", eventProjectionComplete);
        data.put("usage", usageData(value.runtimeResult().usage(), providerUsageDetails));
        data.put("finalTextSha256", ExactTextDigests.sha256(text));
        data.put("finalTextCharacters", text.length());
        data.put("finalTextChunks", chunkCount(text));
        data.put("changeCount", value.changes().files().size());
        data.put("changeEvidenceTruncated", value.changes().truncated());
        data.put("verification", Map.copyOf(verification));
        data.put("execution", Map.copyOf(execution));
        data.put("artifacts", List.copyOf(references));
        // RunEventProjector replaces this bounded placeholder with exact receipts
        // captured before Tool release. The Product Host performs the same
        // merge when restart-safe evidence is read.
        data.put("approvalReceipts", List.of());
        runPresentationDetails.forEach((key, presentationValue) -> {
            if (data.putIfAbsent(key, presentationValue) != null) {
                throw new IllegalArgumentException("Run presentation details cannot replace terminal field: " + key);
            }
        });
        return Map.copyOf(data);
    }

    /** Projects explicit task criteria from the exact retained Run verification evidence. */
    static AppProtocol.TaskCriterionEvidenceResult criterionEvidence(AppProtocol.TaskBriefReadResult brief,
            AppProtocol.SessionRunEvidenceResult evidence) {
        if (brief.revision() == 0) {
            return new AppProtocol.TaskCriterionEvidenceResult(brief.sessionId(), 0, "", List.of());
        }
        AppProtocol.SessionRunEvidence latest =
                evidence.items().isEmpty() ? null : evidence.items().get(evidence.items().size() - 1);
        String runId = latest == null ? "" : latest.runId();
        List<AppProtocol.TaskCriterionEvidence> criteria = brief
            .successCriteria()
            .stream()
            .map(criterion -> criterionEvidence(brief.revision(), criterion, latest))
            .toList();
        return new AppProtocol.TaskCriterionEvidenceResult(brief.sessionId(), brief.revision(), runId, criteria);
    }

    private static AppProtocol.TaskCriterionEvidence criterionEvidence(long briefRevision,
            AppProtocol.TaskBriefItem criterion, AppProtocol.SessionRunEvidence latest) {
        if (criterion.evidenceBinding() == AppProtocol.TaskCriterionEvidenceBinding.NONE) {
            return unknownCriterion(criterion.id(), "criterion.unbound", latest);
        }
        if (latest == null) {
            return unknownCriterion(criterion.id(), "criterion.run-evidence-missing", null);
        }
        Object revision = latest.data().get("taskBriefRevision");
        if (!(revision instanceof Number number) || number.longValue() != briefRevision) {
            return unknownCriterion(criterion.id(), "criterion.brief-revision-mismatch", latest);
        }
        Object rawVerification = latest.data().get("verification");
        if (!(rawVerification instanceof Map<?, ?> verification) || !"COMPLETED".equals(latest.data().get("status"))
                || !Boolean.TRUE.equals(verification.get("admitted")) || !"CURRENT"
            .equals(verification.get("relation")) || !Boolean.TRUE.equals(verification.get("scopeComplete"))
                || !Boolean.TRUE.equals(verification.get("evidenceComplete"))
                || !(verification.get("commandDigest") instanceof String commandDigest)
                || !(verification.get("workspaceDigest") instanceof String workspaceDigest)) {
            return unknownCriterion(criterion.id(), "criterion.current-verification-unavailable", latest);
        }
        return new AppProtocol.TaskCriterionEvidence(criterion.id(), AppProtocol.TaskCriterionEvidenceStatus.VERIFIED,
                "criterion.current-verification", latest.runId(), latest.occurredAt(), commandDigest, workspaceDigest);
    }

    private static AppProtocol.TaskCriterionEvidence unknownCriterion(String criterionId, String reasonCode,
            AppProtocol.SessionRunEvidence latest) {
        return new AppProtocol.TaskCriterionEvidence(criterionId, AppProtocol.TaskCriterionEvidenceStatus.UNKNOWN,
                reasonCode, latest == null ? "" : latest.runId(), latest == null ? "" : latest.occurredAt(), "", "");
    }

    private static Map<String, Object> usageData(ModelUsage usage, Map<String, Object> providerUsageDetails) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("inputTokens", Long.toString(usage.inputTokens()));
        data.put("outputTokens", Long.toString(usage.outputTokens()));
        data.put("cost", usage.cost().toPlainString());
        data.put("inputTokensReported", usage.inputTokensReported());
        data.put("outputTokensReported", usage.outputTokensReported());
        data.put("costReported", usage.costReported());
        data.put("complete", usage.complete());
        providerUsageDetails.forEach((key, value) -> {
            if (data.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Provider usage details cannot replace Runtime field: " + key);
            }
        });
        return Map.copyOf(data);
    }

    private static int chunkCount(String value) {
        int count = 0;
        int offset = 0;
        while (offset < value.length()) {
            int end = Math.min(value.length(), offset + FINAL_TEXT_CHUNK_CHARACTERS);
            if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) {
                end--;
            }
            count++;
            offset = end;
        }
        return count;
    }

}
