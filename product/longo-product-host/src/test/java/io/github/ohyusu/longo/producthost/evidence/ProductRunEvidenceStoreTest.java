package io.github.ohyusu.longo.producthost.evidence;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.runtime.CodeApprovalReceipt;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidencePage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunDiffPage;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class ProductRunEvidenceStoreTest {
    @TempDir
    Path temporary;

    @Test
    void admitsOnlyAnExactRuntimeCompletedDeliveryCheckpointForNormalContinuation() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-completed-delivery"));
        ProductRunEvidenceStore store =
                new ProductRunEvidenceStore(privateDirectory("state-completed-delivery"), workspace);
        SessionId session = SessionId.of("session-completed-delivery");
        store.write(evidence(session, "run-completed-delivery", 4));

        assertThat(store.matchesContinuableDelivery(session, 4,
                new CodeDeliveryRecoveryState(Map.of("src/Main.java", "absent"), Map.of("src/Main.java", "a".repeat(64)),
                        "b".repeat(64))))
            .isTrue();
        assertThat(store.matchesContinuableDelivery(session, 4,
                new CodeDeliveryRecoveryState(Map.of("src/Main.java", "absent"), Map.of("src/Main.java", "c".repeat(64)),
                        "b".repeat(64))))
            .isFalse();

        SessionId unverified = SessionId.of("session-unverified-delivery");
        CodeSessionRunEvidence completed = evidence(unverified, "run-unverified-delivery", 5);
        Map<String, Object> unverifiedData = new LinkedHashMap<>(completed.data());
        unverifiedData.put("status", "PARTIAL");
        unverifiedData.put("reasonCode", "code.verification-required");
        store.write(
                new CodeSessionRunEvidence(completed.sessionId(), completed.sessionVersion(), completed.runId(),
                        completed.occurredAt(), completed.terminalType(), unverifiedData, completed.diffEntries()));

        CodeDeliveryRecoveryState exactUnverified = new CodeDeliveryRecoveryState(Map.of("src/Main.java", "absent"),
                Map.of("src/Main.java", "a".repeat(64)), "b".repeat(64));
        assertThat(store.matchesContinuableDelivery(unverified, 5, exactUnverified))
            .as("verification debt must not be projected as an interrupted delivery")
            .isTrue();

        unverifiedData.put("runtimeTermination", "MODEL_FAILURE");
        SessionId interrupted = SessionId.of("session-interrupted-delivery");
        store.write(
                new CodeSessionRunEvidence(interrupted, 6, RunId.of("run-interrupted-delivery"),
                        completed.occurredAt().plusSeconds(1), CodeSessionRunEvidence.TerminalType.FAILED,
                        unverifiedData, completed.diffEntries()));
        assertThat(store.matchesContinuableDelivery(interrupted, 6, exactUnverified)).isFalse();
    }

    @Test
    void persistsApprovalReceiptsBeforeRunEvidenceAndRestoresThemByRun() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        SessionId session = SessionId.of("session-approval-receipt");
        CodeApprovalReceipt receipt = new CodeApprovalReceipt(session.value(), RunId.of("run-approval-receipt"),
                TurnId.of("turn-approval-receipt"), "call-approval-receipt", "approval-receipt", "run_command",
                "e".repeat(64), EffectKind.WRITE, "product.exact-effect-approval", Instant.parse("2026-08-16T09:01:00Z"),
                CodeApprovalReceipt.Outcome.APPROVED, "local-user", "Reviewed exact command",
                Instant.parse("2026-08-16T09:00:00Z"), CodeApprovalReceipt.Scope.PROJECT, false,
                "grant_" + "f".repeat(32), "EXACT_CALL");
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        writer.writeApprovalReceipt(receipt);
        writer.writeApprovalReceipt(receipt);
        CodeSessionRunEvidence evidence = evidence(session, receipt.runId().value(), 3);
        writer.write(evidence);

        CodeSessionRunEvidence restored =
                new ProductRunEvidenceStore(state, workspace).page(session, 3, 4, 10).items().get(0);
        assertThat(restored.data().get("approvalReceipts")).isEqualTo(List.of(receipt.data()));

        CodeApprovalReceipt conflict = new CodeApprovalReceipt(receipt.sessionId(), receipt.runId(), receipt.turnId(),
                receipt.toolCallId(), receipt.approvalId(), receipt.toolName(), receipt.argumentsSha256(),
                receipt.effectKind(), receipt.policy(), receipt.requestExpiresAt(), receipt.outcome(), receipt.actor(),
                "Changed reason", receipt.decidedAt(), receipt.scope(), receipt.automatic(), receipt.grantScopeId(),
                receipt.grantKind());
        assertThatThrownBy(() -> writer.writeApprovalReceipt(conflict))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("conflicts");
    }

    @Test
    void approvalReceiptsRetainExactSessionIdentitiesAcrossRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-approval-exact-session"));
        Path state = privateDirectory("state-approval-exact-session");
        List<SessionId> sessions = List.of(
                SessionId.of("approval\nsession"),
                SessionId.of("approval\tsession"),
                SessionId.of("approval" + (char) 1 + "session"),
                SessionId.of("approval-" + (char) 0xD800),
                SessionId.of("approval-" + (char) 0xD801),
                SessionId.of("approval-" + (char) 0xDC00),
                SessionId.of("approval-" + (char) 0xFFFD),
                SessionId.of("approval-" + new String(Character.toChars(0x1F680))),
                SessionId.of("s".repeat(160)));
        RunId runId = RunId.of("run-shared-across-exact-sessions");
        List<CodeApprovalReceipt> receipts = new ArrayList<>();
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        for (SessionId session : sessions) {
            CodeApprovalReceipt receipt = exactReceipt(session, runId);
            writer.writeApprovalReceipt(receipt);
            writer.writeApprovalReceipt(receipt);
            writer.write(evidence(session, runId.value(), 3));
            receipts.add(receipt);
        }

        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        for (int index = 0; index < sessions.size(); index++) {
            CodeSessionRunEvidence restored = restarted.page(sessions.get(index), 3, 4, 10).items().get(0);
            assertThat(restored.data().get("approvalReceipts")).isEqualTo(List.of(receipts.get(index).data()));
        }
    }

    @Test
    void approvalReasonsRetainCanonicalMultilineFeedbackAcrossRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-approval-reasons"));
        Path state = privateDirectory("state-approval-reasons");
        List<String> reasons = List.of("Use the read-only command.\n\tDo not modify the workspace.",
                "\u00A0Reviewed with non-breaking boundary spaces\u00A0", "r".repeat(1_024));
        List<CodeApprovalReceipt> receipts = new ArrayList<>();
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        for (int index = 0; index < reasons.size(); index++) {
            SessionId session = SessionId.of("session-approval-reason-" + index);
            String reason = reasons.get(index);
            AppProtocol.ApprovalRespondParams response = new AppProtocol.ApprovalRespondParams("approval-reason",
                    AppProtocol.ApprovalOutcome.DENIED, AppProtocol.ApprovalScope.ONCE, "local-user",
                    " \t" + reason + "\n ");
            assertThat(response.reason()).isEqualTo(reason);
            CodeApprovalReceipt receipt = new CodeApprovalReceipt(session.value(), RunId.of("run-approval-reason"),
                    TurnId.of("turn-approval-reason"), "call-approval-reason", response.approvalId(), "run_command",
                    "e".repeat(64), EffectKind.WRITE, "product.exact-effect-approval",
                    Instant.parse("2026-08-16T09:01:00Z"), CodeApprovalReceipt.Outcome.REJECTED, response.actor(),
                    response.reason(), Instant.parse("2026-08-16T09:00:00Z"), CodeApprovalReceipt.Scope.ONCE, false,
                    "", "");
            writer.writeApprovalReceipt(receipt);
            writer.write(evidence(session, receipt.runId().value(), 3));
            receipts.add(receipt);
        }

        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        for (CodeApprovalReceipt receipt : receipts) {
            CodeSessionRunEvidence restored =
                    restarted.page(SessionId.of(receipt.sessionId()), 3, 4, 10).items().get(0);
            assertThat(restored.data().get("approvalReceipts")).isEqualTo(List.of(receipt.data()));
        }
    }

    @Test
    void approvalReceiptsRetainExactProviderCallIdentitiesAcrossRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-approval-call-identities"));
        Path state = privateDirectory("state-approval-call-identities");
        SessionId session = SessionId.of("session-approval-call-identities");
        RunId run = RunId.of("run-approval-call-identities");
        List<String> callIds = List.of("provider\ncall", "provider\tcall",
                "provider" + (char) 0x85 + "call", "provider" + (char) 0x202E + "call",
                "provider-" + (char) 0xD800, "provider-" + (char) 0xD801,
                "provider-" + (char) 0xDC00, "\u00A0provider-call\u00A0",
                "provider-" + new String(Character.toChars(0x1F680)), "c".repeat(160));
        List<CodeApprovalReceipt> receipts = new ArrayList<>();
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        for (int index = 0; index < callIds.size(); index++) {
            CodeApprovalReceipt receipt = exactReceipt(session, run, callIds.get(index), "approval-call-id-" + index);
            writer.writeApprovalReceipt(receipt);
            writer.writeApprovalReceipt(receipt);
            receipts.add(receipt);
        }
        writer.write(evidence(session, run.value(), 3));

        CodeSessionRunEvidence restored = new ProductRunEvidenceStore(state, workspace)
                .page(session, 3, 4, 10).items().get(0);
        assertThat(restored.data().get("approvalReceipts"))
            .isEqualTo(receipts.stream().map(CodeApprovalReceipt::data).toList());
        for (String invalid : List.of("", "c".repeat(161), " call", "call ", "\tcall", "call\n")) {
            assertThatThrownBy(() -> exactReceipt(session, run, invalid, "invalid-call"))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void retainsAnEmptyZeroSnapshotAfterLaterEvidenceIsPublished() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-empty-session"));
        Path state = privateDirectory("state-empty-session");
        SessionId session = SessionId.of("session-empty");
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        CodeSessionRunEvidencePage empty = writer.page(session, 0, 1, 10);
        assertThat(empty.snapshotVersion()).isZero();
        assertThat(empty.beforeVersion()).isOne();
        assertThat(empty.items()).isEmpty();
        assertThat(empty.hasMore()).isFalse();
        assertThat(empty.nextBeforeVersion()).isZero();

        CodeSessionRunEvidence later = evidence(session, "run-later", 2);
        writer.write(later);
        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        assertThat(restarted.page(session, 0, 1, 10)).isEqualTo(empty);
        assertThat(restarted.page(session, 2, 3, 10).items()).containsExactly(later);
        assertThatThrownBy(() -> restarted.page(session, 0, 2, 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void restoresAtomicRunEvidenceAcrossStoreProcessesAndPagesBackward() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        SessionId session = SessionId.of("session-evidence");
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        CodeSessionRunEvidence first = evidence(session, "run-first", 2);
        CodeSessionRunEvidence second = evidence(session, "run-second", 4);
        writer.write(first);
        writer.write(second);
        writer.write(second);

        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        CodeSessionRunEvidencePage newest = restarted.page(session, 4, 5, 1);
        assertThat(newest.items()).containsExactly(second);
        assertThat(newest.hasMore()).isTrue();
        assertThat(newest.nextBeforeVersion()).isEqualTo(4);

        CodeSessionRunEvidencePage older = restarted.page(session, 4, newest.nextBeforeVersion(), 1);
        assertThat(older.items()).containsExactly(first);
        assertThat(older.hasMore()).isFalse();
        assertThat(older.nextBeforeVersion()).isZero();
    }

    @Test
    void derivesTerminalTypeFromRuntimeFactsWhenReadingPersistedEvidence() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-canonical-terminal"));
        Path state = privateDirectory("state-canonical-terminal");
        SessionId session = SessionId.of("session-canonical-terminal");
        CodeSessionRunEvidence expected = evidence(session, "run-canonical-terminal", 2);
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        writer.write(expected);

        Path record;
        try (var paths = Files.walk(state)) {
            record = paths.filter(path -> path.getFileName().toString().endsWith(".json"))
                .findFirst()
                .orElseThrow();
        }
        String persisted = Files.readString(record);
        String completedTerminal = "\"terminalType\":\"COMPLETED\"";
        String failedTerminal = completedTerminal.replace("COMPLETED", "FAILED");
        assertThat(persisted).contains(completedTerminal);
        Files.writeString(record, persisted.replace(completedTerminal, failedTerminal));

        CodeSessionRunEvidence restored =
                new ProductRunEvidenceStore(state, workspace).page(session, 2, 3, 10).items().get(0);
        assertThat(restored.terminalType()).isEqualTo(CodeSessionRunEvidence.TerminalType.COMPLETED);
        assertThat(restored.data()).containsEntry("runtimeTermination", "COMPLETED");
    }

    @Test
    void isolatesOneSessionPageFromUnrelatedEvidenceRecords() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        SessionId requested = SessionId.of("session-requested");
        SessionId unrelated = SessionId.of("session-unrelated");
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        CodeSessionRunEvidence expected = evidence(requested, "run-requested", 3);
        writer.write(expected);
        writer.write(evidence(unrelated, "run-unrelated", 2));
        String unrelatedPrefix = sha256(unrelated.value());

        Path unrelatedRecord;
        try (var paths = Files.walk(state)) {
            unrelatedRecord = paths.filter(path -> path.getFileName().toString().endsWith(".json"))
                .filter(path -> path.getFileName().toString().contains(unrelatedPrefix))
                .findFirst()
                .orElseThrow();
        }
        Files.writeString(unrelatedRecord, "{}\n");

        CodeSessionRunEvidencePage page = new ProductRunEvidenceStore(state, workspace).page(requested, 3, 4, 10);
        assertThat(page.items()).containsExactly(expected);
        assertThat(new ProductRunEvidenceStore(state, workspace).latestBySession(Map.of(requested, 3L)))
            .containsExactlyEntriesOf(Map.of(requested, expected));
    }

    @Test
    void projectsLatestTerminalEvidenceWithinEachRequestedSessionSnapshot() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        SessionId firstSession = SessionId.of("session-first-summary");
        SessionId secondSession = SessionId.of("session-second-summary");
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        writer.write(evidence(firstSession, "run-first-old", 2));
        writer.write(evidence(firstSession, "run-first-new", 5));
        writer.write(evidence(secondSession, "run-second", 3));

        Map<SessionId, CodeSessionRunEvidence> latest =
                new ProductRunEvidenceStore(state, workspace)
            .latestBySession(Map.of(firstSession, 4L, secondSession, 3L));

        assertThat(latest).containsOnlyKeys(firstSession, secondSession);
        assertThat(latest.get(firstSession).runId()).isEqualTo(RunId.of("run-first-old"));
        assertThat(latest.get(secondSession).runId()).isEqualTo(RunId.of("run-second"));
    }

    @Test
    void publishedRecordsRemainQueryableBeyondTwentyThousandAndPagesStayBounded() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-large-history"));
        Path state = privateDirectory("state-large-history");
        SessionId session = SessionId.of("session-large-history");
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);
        store.write(evidence(session, "run-seed", 1));
        Path records;
        try (var paths = Files.walk(state)) {
            records = paths
                .filter(path -> path.getFileName().toString().equals("records"))
                .findFirst()
                .orElseThrow();
        }
        Path seed = records.resolve(sha256(session.value()) + "-" + sha256("run-seed") + ".json");
        String template = Files.readString(seed);
        // Seed immutable valid records directly; the boundary-crossing record
        // must go through public publication, not a fixture-only code path.
        for (int version = 2; version <= 20_000; version++) {
            String run = "run-" + version;
            Path path = records.resolve(sha256(session.value()) + "-" + sha256(run) + ".json");
            Files.writeString(path,
                    template.replace("\"sessionVersion\":1", "\"sessionVersion\":" + version).replace("\"run-seed\"",
                            "\"" + run + "\""));
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
        CodeSessionRunEvidence last = evidence(session, "run-last", 20_001);
        store.write(last);
        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        assertThat(restarted.latestBySession(Map.of(session, 20_001L))).containsEntry(session, last);
        CodeSessionRunEvidencePage page = restarted.page(session, 20_001, 20_002, 2);
        assertThat(page.items()).extracting(CodeSessionRunEvidence::sessionVersion).containsExactly(20_000L, 20_001L);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextBeforeVersion()).isEqualTo(20_000);
        assertThat(restarted.page(session, 20_001, page.nextBeforeVersion(), 2).items())
            .extracting(CodeSessionRunEvidence::sessionVersion)
            .containsExactly(19_998L, 19_999L);
    }

    @Test
    void validatesAllArtifactClaimsBeforeRetainingAnyContent() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-claim-budget"));
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(privateDirectory("state-claim-budget"), workspace);
        CodeSessionRunEvidence original = evidence(SessionId.of("session-claims"), "run-claims", 2);
        Map<String, Object> data = new LinkedHashMap<>(original.data());
        List<Map<String, Object>> claims = new ArrayList<>();
        for (int index = 0; index < 17; index++) {
            claims.add(Map.of("uri", "artifact://" + String.format("%032x", index), "stream", "stdout", "toolCallId",
                    "call-" + index, "digest", "a".repeat(64), "sizeBytes", 16L * 1_024 * 1_024, "truncated", false));
        }
        data.put("artifacts", claims);
        CodeSessionRunEvidence oversized = new CodeSessionRunEvidence(original.sessionId(), original.sessionVersion(),
                original.runId(), original.occurredAt(), original.terminalType(), data, original.diffEntries());
        AtomicInteger reads = new AtomicInteger();
        assertThatThrownBy(() -> store.write(oversized, (uri, offset, limit) -> {
            reads.incrementAndGet();
            throw new AssertionError("Invalid aggregate claims must not start retaining artifacts");
        }))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("byte bound");
        assertThat(reads).hasValue(0);
        assertThat(store.exactRun(original.sessionId(), original.runId())).isEmpty();
    }

    @Test
    void rejectsConflictingIdentityAndMalformedPersistedEvidence() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        SessionId session = SessionId.of("session-evidence");
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);
        store.write(evidence(session, "run-one", 2));

        assertThatThrownBy(() -> store.write(evidence(session, "run-one", 3)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("conflicts");

        Path record;
        try (var paths = Files.walk(state)) {
            record = paths.filter(path -> path.getFileName().toString().endsWith(".json"))
                .findFirst()
                .orElseThrow();
        }
        Files.writeString(record, "{}\n");
        assertThatThrownBy(() -> new ProductRunEvidenceStore(state, workspace).page(session, 3, 4, 10))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("failed schema");
    }

    @Test
    void retainsDiffReasonIdentitySeparatelyFromItsExplanation() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-diff-reason"));
        Path state = privateDirectory("state-diff-reason");
        SessionId session = SessionId.of("session-diff-reason");
        RunId run = RunId.of("run-diff-reason");
        String explanation = "Current content cannot be displayed; this explanation may change.";
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("src/Main.java", "absent", "b".repeat(64),
                -1, -1, "", "", 0, false, CodeWorkspaceDiffEntry.CURRENT_CONTENT_UNAVAILABLE, explanation);
        new ProductRunEvidenceStore(state, workspace).write(new CodeSessionRunEvidence(session, 2, run,
                Instant.parse("2026-08-16T09:00:02Z"), CodeSessionRunEvidence.TerminalType.COMPLETED,
                terminalData("b".repeat(64)), List.of(diff)));

        assertThat(new ProductRunEvidenceStore(state, workspace).diff(session, 2, run, 0, 16).entries())
            .singleElement()
            .satisfies(restored -> {
                assertThat(restored.unavailableReasonCode()).isEqualTo(CodeWorkspaceDiffEntry.CURRENT_CONTENT_UNAVAILABLE);
                assertThat(restored.unavailableReason()).isEqualTo(explanation);
            });
    }

    @Test
    void rejectsOlderRunEvidenceSchemaWithoutTreatingTheRecordAsMissing() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-old-schema"));
        Path state = privateDirectory("state-old-schema");
        SessionId session = SessionId.of("session-old-schema");
        new ProductRunEvidenceStore(state, workspace).write(evidence(session, "run-old-schema", 2));
        Path record;
        try (var paths = Files.walk(state)) {
            record = paths.filter(path -> path.getParent().getFileName().toString().equals("records"))
                .filter(path -> path.getFileName().toString().endsWith(".json"))
                .findFirst()
                .orElseThrow();
        }
        String current = Files.readString(record);
        assertThat(current).contains("\"schemaVersion\":2");
        String unsupported = current.replace("\"schemaVersion\":2", "\"schemaVersion\":1");
        Files.writeString(record, unsupported);

        assertThatThrownBy(() -> new ProductRunEvidenceStore(state, workspace).page(session, 2, 3, 10))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("failed schema");
        assertThat(Files.readString(record)).isEqualTo(unsupported);
    }

    @Test
    void retainsExactDiffArtifactsBeforePublishingRestartSafeEvidence() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        SessionId session = SessionId.of("session-diff-artifact");
        String uri = "artifact://0123456789abcdef0123456789abcdef";
        byte[] patch = ("--- a/src/Main.java\n" + "+++ b/src/Main.java\n" + "@@ -0,0 +1 @@\n" + "+class Main {}\n")
            .getBytes(StandardCharsets.UTF_8);
        String patchDigest = sha256(patch);
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("src/Main.java", "absent", "b".repeat(64), 1, 0, uri,
                patchDigest, patch.length, true, "", "");
        CodeSessionRunEvidence evidence = new CodeSessionRunEvidence(session, 3, RunId.of("run-diff-artifact"),
                Instant.parse("2026-08-16T09:00:03Z"), CodeSessionRunEvidence.TerminalType.COMPLETED,
                terminalData("b".repeat(64)), List.of(diff));
        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        writer.write(evidence, (requested, offset, maximum) -> {
            assertThat(requested).isEqualTo(uri);
            int start = Math.toIntExact(offset);
            int end = Math.min(patch.length, start + maximum);
            return new CodeArtifactPage(uri, patchDigest, patch.length, offset, Arrays.copyOfRange(patch, start, end),
                    end == patch.length);
        });

        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        CodeSessionRunDiffPage page = restarted.diff(session, 3, evidence.runId(), 0, 16);
        assertThat(page.entries()).containsExactly(diff);
        assertThat(page.nextCursor()).isEqualTo(-1);
        CodeArtifactPage restored = restarted.readArtifact(uri, patchDigest, patch.length, 0, 1_024);
        assertThat(restored.bytes()).isEqualTo(patch);
        assertThat(restored.endOfArtifact()).isTrue();
        var shared = SessionId.of("shared-artifact-session");
        writer.write(new CodeSessionRunEvidence(shared, evidence.sessionVersion(), evidence.runId(), evidence.occurredAt(),
                evidence.terminalType(), evidence.data(), evidence.diffEntries()), (requested, offset, maximum) -> restored);
        restarted.deleteSession(session);
        assertThat(restarted.readArtifact(uri, patchDigest, patch.length, 0, 1024).bytes()).isEqualTo(patch);
        restarted.deleteSession(shared);
        try (var paths = Files.walk(state)) {
            assertThat(paths.noneMatch(path -> path.getFileName().toString().equals(uri.substring(11) + ".data"))).isTrue();
        }
    }

    @Test
    void keepsAllChangedPathsWhenAvailablePatchesExceedRetention() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        var session = SessionId.of("session-patch-budget");
        byte[] patch = "patch".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(patch);
        var entries = java.util.stream.IntStream.range(0, 513).mapToObj(i ->
                new CodeWorkspaceDiffEntry("item-" + i, "absent", "b".repeat(64), 1, 0,
                        "artifact://%032x".formatted(i), digest, patch.length, true, "", "")).toList();
        var data = new java.util.LinkedHashMap<>(terminalData("b".repeat(64)));
        data.put("changeCount", 513);
        var run = RunId.of("run-patch-budget");
        var writer = new ProductRunEvidenceStore(state, workspace);
        writer.write(new CodeSessionRunEvidence(session, 3, run, Instant.parse("2026-08-16T09:00:03Z"),
                CodeSessionRunEvidence.TerminalType.COMPLETED, data, entries),
                (uri, offset, max) -> new CodeArtifactPage(uri, digest, patch.length, 0, patch, true));
        var restored = new ProductRunEvidenceStore(state, workspace).exactRun(session, run).orElseThrow().diffEntries();
        assertThat(restored).hasSize(513);
        assertThat(restored.stream().filter(CodeWorkspaceDiffEntry::patchAvailable)).hasSize(512);
        assertThat(restored.stream().filter(entry -> !entry.patchAvailable())).singleElement()
                .satisfies(entry -> assertThat(entry.unavailableReasonCode())
                        .isEqualTo(CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED));
    }

    @Test
    void doesNotPublishEvidenceWhenAdvertisedArtifactFailsIntegrity() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = privateDirectory("state");
        SessionId session = SessionId.of("session-invalid-artifact");
        String uri = "artifact://fedcba9876543210fedcba9876543210";
        byte[] patch = "patch".getBytes(StandardCharsets.UTF_8);
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("src/Main.java", "absent", "c".repeat(64), 1, 0, uri,
                sha256(patch), patch.length, true, "", "");
        CodeSessionRunEvidence evidence = new CodeSessionRunEvidence(session, 2, RunId.of("run-invalid-artifact"),
                Instant.parse("2026-08-16T09:00:02Z"), CodeSessionRunEvidence.TerminalType.COMPLETED,
                terminalData("c".repeat(64)), List.of(diff));
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);

        assertThatThrownBy(() -> store.write(evidence, (requested, offset, maximum) -> new CodeArtifactPage(uri,
                "d".repeat(64), patch.length, offset, patch, true)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("disagrees");
        try (var paths = Files.walk(state)) {
            assertThat(paths.noneMatch(path -> path.getFileName().toString().endsWith(".json"))).isTrue();
        }
    }

    @Test
    void retainsExactCommandOutputProducerIdentityAcrossRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-command-output"));
        Path state = privateDirectory("state-command-output");
        SessionId session = SessionId.of("session-command-output");
        String uri = "artifact://0123456789abcdef0123456789abcdef";
        byte[] output = "tests passed\n".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(output);
        Map<String, Object> data = new LinkedHashMap<>(terminalData("a".repeat(64)));
        data.put("changeCount", 0);
        data.put("artifacts",
                List.of(Map.of("uri", uri, "stream", "stdout", "toolCallId", "call-test-command", "digest", digest,
                        "sizeBytes", (long) output.length, "truncated", false)));
        CodeSessionRunEvidence evidence = new CodeSessionRunEvidence(session, 2, RunId.of("run-command-output"),
                Instant.parse("2026-08-16T09:00:02Z"), CodeSessionRunEvidence.TerminalType.COMPLETED, data, List.of());

        ProductRunEvidenceStore writer = new ProductRunEvidenceStore(state, workspace);
        writer.write(evidence, (requested, offset, maximum) -> {
            assertThat(requested).isEqualTo(uri);
            int start = Math.toIntExact(offset);
            int end = Math.min(output.length, start + maximum);
            return new CodeArtifactPage(uri, digest, output.length, offset, Arrays.copyOfRange(output, start, end),
                    end == output.length);
        });

        CodeSessionRunEvidence restored =
                new ProductRunEvidenceStore(state, workspace).page(session, 2, 3, 10).items().get(0);
        assertThat(restored.data().get("artifacts")).isEqualTo(data.get("artifacts"));
    }

    @Test
    void deletingADistinctLegalSessionCannotRemoveAnotherSessionsEvidence() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-delete-exact"));
        Path state = privateDirectory("state-delete-exact");
        SessionId retained = SessionId.of("session?");
        SessionId distinct = SessionId.of("session" + (char) 0xD800);
        CodeSessionRunEvidence original = evidence(retained, "run", 2);
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);
        store.write(original);
        assertThat(store.exactRun(retained, original.runId())).contains(original);
        store.deleteSession(distinct);
        assertThat(new ProductRunEvidenceStore(state, workspace).exactRun(retained, original.runId()))
                .as("Deleting an absent exact Session must not remove another Session's record").contains(original);
    }

    @Test
    void managedReviewLookupKeepsItsExactSessionOwner() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-review-exact"));
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(privateDirectory("state-review-exact"), workspace);
        SessionId retained = SessionId.of("session?");
        SessionId distinct = SessionId.of("session" + (char) 0xD800);
        byte[] review = "{\"review\":\"original\"}".getBytes(StandardCharsets.UTF_8);
        String reference = "sha256:" + sha256(review);
        store.retainManagedReview(retained, reference, review);
        assertThat(store.managedReview(retained, reference)).hasValueSatisfying(value -> assertThat(value).isEqualTo(review));
        assertThat(store.managedReview(distinct, reference))
                .as("A content reference does not substitute for the exact Session owner").isEmpty();
    }

    @Test
    void retainedRunTextPreservesAcceptedCodeUnitsAcrossRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-text-exact"));
        Path state = privateDirectory("state-text-exact");
        SessionId session = SessionId.of("session" + (char) 0xD800);
        RunId run = RunId.of("run" + (char) 0xDC00);
        CodeSessionRunEvidence seed = evidence(session, run.value(), 2);
        Map<String, Object> data = new LinkedHashMap<>(seed.data());
        data.put("explanation", "Retained " + (char) 0xD801 + " and " + (char) 0xDC01);
        CodeSessionRunEvidence original = new CodeSessionRunEvidence(session, 2, run, seed.occurredAt(),
                seed.terminalType(), data, seed.diffEntries());
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);
        store.write(original);
        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        assertThat(restarted.exactRun(session, run)).contains(original);
    }

    @Test
    void distinctAcceptedRunIdsKeepIndependentRecordsAndApprovalReceipts() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-approval-exact"));
        Path state = privateDirectory("state-approval-exact");
        SessionId session = SessionId.of("session");
        CodeSessionRunEvidence first = evidence(session, "run?", 2);
        CodeSessionRunEvidence second = evidence(session, "run" + (char) 0xD800, 3);
        CodeApprovalReceipt firstReceipt = exactReceipt(session, first.runId());
        CodeApprovalReceipt secondReceipt = exactReceipt(session, second.runId());
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);
        store.write(first);
        store.writeApprovalReceipt(firstReceipt);
        store.write(second);
        store.writeApprovalReceipt(secondReceipt);
        ProductRunEvidenceStore restarted = new ProductRunEvidenceStore(state, workspace);
        assertThat(restarted.exactRun(session, first.runId())).contains(first);
        assertThat(restarted.exactRun(session, second.runId())).contains(second);
        assertThat(restarted.page(session, 3, 4, 10).items())
                .extracting(value -> value.data().get("approvalReceipts"))
                .containsExactly(List.of(firstReceipt.data()), List.of(secondReceipt.data()));
    }

    @Test
    void deliveryOperationDirectoriesKeepExactTupleBoundaries() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-operation-exact"));
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(privateDirectory("state-operation-exact"), workspace);
        Path first = store.deliveryOperationDirectory(SessionId.of("s"), RunId.of("r\0x"), "o");
        Path second = store.deliveryOperationDirectory(SessionId.of("s\0r"), RunId.of("x"), "o");
        Path third = store.deliveryOperationDirectory(SessionId.of("s"), RunId.of("r"), "x\0o");
        assertThat(List.of(first, second, third)).doesNotHaveDuplicates();
        assertThat(store.deliveryOperationDirectory(SessionId.of("s"), RunId.of("r\0x"), "o")).isEqualTo(first);
        assertThat(store.deliveryOperationDirectory(SessionId.of("s"), RunId.of("r"), "o" + (char) 0xD800))
                .isNotEqualTo(store.deliveryOperationDirectory(SessionId.of("s"), RunId.of("r"), "o?"));
    }

    private static CodeApprovalReceipt exactReceipt(SessionId session, RunId run) {
        return exactReceipt(session, run, "call", "approval");
    }

    private static CodeApprovalReceipt exactReceipt(SessionId session, RunId run, String callId, String approvalId) {
        return new CodeApprovalReceipt(session.value(), run, TurnId.of("turn-" + run.value()), callId,
                approvalId, "run_command", "e".repeat(64), EffectKind.WRITE, "product.exact-effect-approval",
                Instant.parse("2026-08-16T09:01:00Z"), CodeApprovalReceipt.Outcome.APPROVED, "local-user",
                "Reviewed exact command", Instant.parse("2026-08-16T09:00:00Z"), CodeApprovalReceipt.Scope.PROJECT,
                false, "grant_" + "f".repeat(32), "EXACT_CALL");
    }

    private static CodeSessionRunEvidence evidence(SessionId sessionId, String runId, long version) {
        String digest = "a".repeat(64);
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("src/Main.java", "absent", digest, -1, -1, "", "", 0,
                false, CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE, "Patch was not retained by the fixture");
        return new CodeSessionRunEvidence(sessionId, version, RunId.of(runId),
                Instant.parse("2026-08-16T09:00:00Z").plusSeconds(version),
                CodeSessionRunEvidence.TerminalType.COMPLETED, terminalData(digest), List.of(diff));
    }

    private Path privateDirectory(String name) throws Exception {
        Path path = Files.createDirectory(temporary.resolve(name));
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        }
        return path;
    }

    private static Map<String, Object> terminalData(String digest) {
        return Map.ofEntries(Map.entry("status", "COMPLETED"), Map.entry("reasonCode", "code.completed"),
                Map.entry("explanation", "Verified"), Map.entry("runtimeTermination", "COMPLETED"),
                Map.entry("runtimeReasonCode", "runtime.completed"), Map.entry("runtimeReason", "Completed"),
                Map.entry("eventProjectionComplete", true),
                Map.entry("usage",
                        Map.of("inputTokens", "10", "outputTokens", "5", "cost", "0.001", "inputTokensReported", true,
                                "outputTokensReported", true, "costReported", true, "complete", true)),
                Map.entry("finalTextSha256", digest), Map.entry("finalTextCharacters", 8),
                Map.entry("finalTextChunks", 1), Map.entry("changeCount", 1),
                Map.entry("changeEvidenceTruncated", false),
                Map.entry("verification",
                        Map.of("required", true, "relation", "CURRENT", "kind", "PROJECT_TEST", "commandDigest", digest,
                                "workspaceDigest", digest, "currentWorkspaceDigest", digest, "scopeComplete", true,
                                "evidenceComplete", true, "admitted", true)),
                Map.entry("execution",
                        Map.of("workspaceAuthority", "WORKSPACE_WRITE", "commandOccurrences", List.of(), "complete",
                                true)), Map.entry("artifacts", List.of()));
    }

    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }

    private static String sha256(String value) throws Exception {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }
}
