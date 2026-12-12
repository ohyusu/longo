package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductWorkspaceRevertServiceTest {
    @TempDir
    Path temporary;

    @Test
    void previewsRestoresAndSurvivesRestartWithoutOverwritingUnrelatedWork() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        Files.writeString(fixture.workspace.resolve("unrelated.txt"), "user work\n");

        AppProtocol.WorkspaceRevertPreviewResult preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.READY);
        assertThat(preview.files()).extracting(AppProtocol.WorkspaceRevertFile::path).containsExactly("src/value.txt");

        String operationId = UUID.randomUUID().toString();
        AppProtocol.WorkspaceRevertParams params = new AppProtocol.WorkspaceRevertParams(operationId,
                fixture.sessionId.value(), fixture.runId.value(), preview.previewDigest());
        AppProtocol.WorkspaceRevertResult result = fixture.service.apply(params);

        assertThat(result.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
        assertThat(Files.readString(fixture.workspace.resolve("unrelated.txt"))).isEqualTo("user work\n");
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).isEmpty();

        ProductWorkspaceRevertService restarted = new ProductWorkspaceRevertService(fixture.workspace,
                fixture.stateDirectory, fixture.evidenceStore, fixture.recoveryStore);
        assertThat(restarted.preview(fixture.previewParams()).outcome())
            .isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.ALREADY_REVERTED);
        assertThat(restarted.reconcile(params).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED);
        assertThat(restarted.revertedRuns(Set.of(
                new ProductWorkspaceRevertService.RevertedRun(fixture.sessionId, fixture.runId))))
            .hasSize(1);
    }

    @Test
    void restoresVerifiedMixedLineEndingsFromUniformFilesInOneTransaction() throws Exception {
        String originalCsv = "id,note\r\n42,\"楼下\n等候\"\r\n";
        String currentCsv = "id,note\r\n43,\"楼下\r\n等候\"\r\n";
        Map<String, String> originals = Map.of("src/orders.csv", originalCsv, "src/manifest.txt", "x\r\ny\nz");
        Map<String, String> edited = Map.of("src/orders.csv", currentCsv, "src/manifest.txt", "x\ny\nchanged");
        Fixture fixture = fixture(originals, edited);
        var checkpoint = fixture.recoveryStore.read(fixture.sessionId).orElseThrow();
        var preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.READY);
        assertThat(preview.files()).hasSize(2);
        for (String path : edited.keySet()) {
            assertThat(CodeDigests.sha256(fixture.workspace.resolve(path))).isEqualTo(checkpoint.expectedFiles().get(path));
        }
        var params = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                fixture.runId.value(), preview.previewDigest());
        assertThat(fixture.service.apply(params).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        for (String path : originals.keySet()) {
            byte[] restored = Files.readAllBytes(fixture.workspace.resolve(path));
            assertThat(restored).isEqualTo(originals.get(path).getBytes(StandardCharsets.UTF_8));
            assertThat(CodeDigests.sha256(restored)).isEqualTo(checkpoint.originalFiles().get(path));
        }
        assertThat(fixture.service.reconcile(params).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED);
    }

    @Test
    void missingOriginalOrDriftOnOnePathLeavesTheWholeCheckpointUntouched() throws Exception {
        Map<String, String> originals = Map.of("src/a", "old\r\nline\n", "src/b", "old b");
        Map<String, String> edited = Map.of("src/a", "new\r\nline\r\n", "src/b", "new b");
        Fixture fixture = fixture(originals, edited);
        var exact = fixture.recoveryStore.read(fixture.sessionId).orElseThrow();
        fixture.recoveryStore.write(fixture.sessionId, new CodeDeliveryRecoveryState(exact.originalFiles(),
                exact.expectedFiles(), Map.of("src/a", originals.get("src/a")), exact.expectedWorkspaceDigest()));
        var missing = fixture.service.preview(fixture.previewParams());
        assertThat(missing.outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.UNAVAILABLE);
        assertThat(Files.readString(fixture.workspace.resolve("src/a"))).isEqualTo(edited.get("src/a"));
        fixture.recoveryStore.write(fixture.sessionId, exact);
        var preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.READY);
        Files.writeString(fixture.workspace.resolve("src/b"), "later user edit");
        var params = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                fixture.runId.value(), preview.previewDigest());
        assertThat(fixture.service.apply(params).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(Files.readString(fixture.workspace.resolve("src/a"))).isEqualTo(edited.get("src/a"));
        assertThat(Files.readString(fixture.workspace.resolve("src/b"))).isEqualTo("later user edit");
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).contains(exact);
    }

    @Test
    void refusesRestorationsThatExceedTheExistingPathOrUpdateTextLimit() throws Exception {
        Map<String, String> originals = new LinkedHashMap<>();
        Map<String, String> edited = new LinkedHashMap<>();
        for (int i = 0; i < 17; i++) {
            originals.put("src/item-" + i, "original");
            edited.put("src/item-" + i, "edited");
        }
        Fixture many = fixture(originals, edited);
        assertThat(many.service.preview(many.previewParams()).outcome())
                .isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.UNAVAILABLE);
        String oversized = "x".repeat(1_048_577);
        for (Fixture fixture : List.of(fixture(oversized, "small"), fixture("small", oversized))) {
            var retained = fixture.recoveryStore.read(fixture.sessionId).orElseThrow();
            var preview = fixture.service.preview(fixture.previewParams());
            assertThat(preview.outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.UNAVAILABLE);
            assertThat(CodeDigests.sha256(fixture.workspace.resolve("src/value.txt")))
                    .isEqualTo(retained.expectedFiles().get("src/value.txt"));
        }
    }

    @Test
    void corruptedRestorationReceiptCannotBecomeASettledFact() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        var preview = fixture.service.preview(fixture.previewParams());
        var params = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                fixture.runId.value(), preview.previewDigest());
        assertThat(fixture.service.apply(params).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        Path receipt;
        try (var files = Files.list(privateRoot(fixture).resolve("receipts"))) {
            receipt = files.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
        }
        String original = Files.readString(receipt);
        for (String invalid : List.of(
                original.replace("\"schemaVersion\":1", "\"schemaVersion\":4294967297"),
                original.replace("\"schemaVersion\":1", "\"schemaVersion\":1.5"),
                original.replace("\"fileCount\":1", "\"fileCount\":4294967297"),
                original.replace("\"fileCount\":1", "\"fileCount\":1.5"),
                original.replace("\"fileCount\":1", "\"fileCount\":1,\"fileCount\":1"),
                original.replace("\"fileCount\":1", "\"unexpected\":1"),
                original + "{}")) {
            assertThat(invalid).isNotEqualTo(original);
            Files.writeString(receipt, invalid);
            assertThatThrownBy(() -> fixture.service.preview(fixture.previewParams()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("receipt");
            assertThat(Files.readString(receipt)).isEqualTo(invalid);
            assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
        }
        Files.writeString(receipt, original);
        assertThat(fixture.service.reconcile(params).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED);
    }

    @Test
    void refusesPostReviewDriftWithoutOverwritingIt() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        AppProtocol.WorkspaceRevertPreviewResult preview = fixture.service.preview(fixture.previewParams());
        Files.writeString(fixture.workspace.resolve("src/value.txt"), "later user edit\n");

        AppProtocol.WorkspaceRevertResult result = fixture.service.apply(
                new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                        fixture.runId.value(), preview.previewDigest()));

        assertThat(result.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("later user edit\n");
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).isPresent();
    }

    @Test
    void restoresAddedAndDeletedFilesFromExactRetainedContent() throws Exception {
        Fixture added = fixture(null, "generated\n");
        AppProtocol.WorkspaceRevertPreviewResult addedPreview = added.service.preview(added.previewParams());
        assertThat(addedPreview.files())
            .extracting(AppProtocol.WorkspaceRevertFile::status)
            .containsExactly(AppProtocol.WorkspaceRevertFileStatus.ADDED);
        AppProtocol.WorkspaceRevertResult addedResult = added.service.apply(
                new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), added.sessionId.value(),
                        added.runId.value(), addedPreview.previewDigest()));
        assertThat(addedResult.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        assertThat(added.workspace.resolve("src/value.txt")).doesNotExist();

        Fixture deleted = fixture("original\n", null);
        AppProtocol.WorkspaceRevertPreviewResult deletedPreview = deleted.service.preview(deleted.previewParams());
        assertThat(deletedPreview.files())
            .extracting(AppProtocol.WorkspaceRevertFile::status)
            .containsExactly(AppProtocol.WorkspaceRevertFileStatus.DELETED);
        AppProtocol.WorkspaceRevertResult deletedResult = deleted.service.apply(
                new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), deleted.sessionId.value(),
                        deleted.runId.value(), deletedPreview.previewDigest()));
        assertThat(deletedResult.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        assertThat(Files.readString(deleted.workspace.resolve("src/value.txt"))).isEqualTo("original\n");
        assertThat(Files.getPosixFilePermissions(deleted.workspace.resolve("src/value.txt")))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void reconcilesRestoredModifiedFilesAfterReceiptStorageRecovers() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        AppProtocol.WorkspaceRevertParams original = failReceiptPublication(fixture);
        ProductWorkspaceRevertService reopened = new ProductWorkspaceRevertService(fixture.workspace,
                fixture.stateDirectory, fixture.evidenceStore, fixture.recoveryStore);

        assertThat(reopened.reconcile(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).isEmpty();
        assertThat(reopened.reconcile(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED);
    }

    @Test
    void reopenedPreviewRetainsTheOriginalUnknownOperation() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        AppProtocol.WorkspaceRevertParams original = failReceiptPublication(fixture);
        ProductWorkspaceRevertService reopened = new ProductWorkspaceRevertService(fixture.workspace,
                fixture.stateDirectory, fixture.evidenceStore, fixture.recoveryStore);

        AppProtocol.WorkspaceRevertPreviewResult preview = reopened.preview(fixture.previewParams());
        assertThat(preview.outcome().name()).isEqualTo("RECOVERY_REQUIRED");
        var retained = io.github.ohyusu.longo.code.evidence.CodeJson.object(
                io.github.ohyusu.longo.code.evidence.CodeJson.write(preview)).get("operation");
        assertThat(retained.size()).isEqualTo(1);
        assertThat(retained.get(0).get("operationId").stringValue()).isEqualTo(original.operationId());
        assertThat(retained.get(0).get("sessionId").stringValue()).isEqualTo(original.sessionId());
        assertThat(retained.get(0).get("runId").stringValue()).isEqualTo(original.runId());
        assertThat(retained.get(0).get("previewDigest").stringValue()).isEqualTo(original.previewDigest());
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).isPresent();
    }

    @Test
    void refusesReconciliationWithoutAnAdmittedOriginalOperation() throws Exception {
        Fixture fixture = fixture(null, "generated\n");
        var preview = fixture.service.preview(fixture.previewParams());
        var original = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(),
                fixture.sessionId.value(), fixture.runId.value(), preview.previewDigest());
        Files.delete(fixture.workspace.resolve("src/value.txt"));

        assertThat(fixture.service.reconcile(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).isPresent();
        assertThat(fixture.service.revertedRuns(Set.of(
                new ProductWorkspaceRevertService.RevertedRun(fixture.sessionId, fixture.runId)))).isEmpty();
    }

    @Test
    void unknownOriginalCannotBeReplacedOrBlindlyRedispatched() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        var original = failReceiptPublication(fixture);
        var other = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(),
                original.sessionId(), original.runId(), original.previewDigest());
        assertThat(fixture.service.apply(other).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(fixture.service.reconcile(other).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(fixture.service.apply(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.UNKNOWN);
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).isPresent();
    }

    @Test
    void settledReceiptCannotAcknowledgeAnotherOperation() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        var preview = fixture.service.preview(fixture.previewParams());
        var original = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(),
                fixture.sessionId.value(), fixture.runId.value(), preview.previewDigest());
        assertThat(fixture.service.apply(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        var other = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(),
                original.sessionId(), original.runId(), original.previewDigest());
        assertThat(fixture.service.apply(other).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(fixture.service.reconcile(other).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(fixture.service.reconcile(original).receipt()).hasSize(1)
                .allMatch(receipt -> receipt.operationId().equals(original.operationId()));
    }

    @Test
    void failedOriginalAdmissionLeavesEveryWorkspaceFileUntouched() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        var preview = fixture.service.preview(fixture.previewParams());
        var original = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(),
                fixture.sessionId.value(), fixture.runId.value(), preview.previewDigest());
        Path intents = privateRoot(fixture).resolve("intents");
        Files.createDirectories(intents);
        Files.setPosixFilePermissions(intents, PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(intents));
            assertThat(fixture.service.apply(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.NOT_REVERTED);
            assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("after\n");
            assertThat(fixture.recoveryStore.read(fixture.sessionId)).isPresent();
        } finally {
            Files.setPosixFilePermissions(intents, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void confirmedNonDispatchRequiresExplicitRetryOfTheSameOriginalOperation() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        var preview = fixture.service.preview(fixture.previewParams());
        var original = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(),
                fixture.sessionId.value(), fixture.runId.value(), preview.previewDigest());
        Path operations = privateRoot(fixture).resolve("operations");
        Files.setPosixFilePermissions(operations, PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(operations));
            assertThat(fixture.service.apply(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.UNKNOWN);
            assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("after\n");
        } finally {
            Files.setPosixFilePermissions(operations, PosixFilePermissions.fromString("rwx------"));
        }
        var reopened = new ProductWorkspaceRevertService(fixture.workspace, fixture.stateDirectory,
                fixture.evidenceStore, fixture.recoveryStore);
        assertThat(reopened.reconcile(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.NOT_REVERTED);
        var safe = reopened.preview(fixture.previewParams());
        assertThat(safe.outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.READY);
        var retained = io.github.ohyusu.longo.code.evidence.CodeJson.object(
                io.github.ohyusu.longo.code.evidence.CodeJson.write(safe)).get("operation");
        assertThat(retained.size()).isEqualTo(1);
        assertThat(retained.get(0).get("operationId").stringValue()).isEqualTo(original.operationId());
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("after\n");
        assertThat(reopened.apply(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
    }

    @Test
    void unresolvedJournalCannotBePromotedToSuccessFromMatchingFileBytes() throws Exception {
        Fixture fixture = fixture("before\n", "after\n");
        var original = failReceiptPublication(fixture);
        Path journal;
        try (var journals = Files.list(privateRoot(fixture).resolve("operations/patch-journal"))) {
            journal = journals.filter(path -> path.getFileName().toString().endsWith(".json")).findFirst().orElseThrow();
        }
        Files.writeString(journal, "{ incomplete original journal");
        var reopened = new ProductWorkspaceRevertService(fixture.workspace, fixture.stateDirectory,
                fixture.evidenceStore, fixture.recoveryStore);

        assertThat(reopened.reconcile(original).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.UNKNOWN);
        assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
        assertThat(Files.readString(journal)).isEqualTo("{ incomplete original journal");
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).isPresent();
    }

    private Path privateRoot(Fixture fixture) throws Exception {
        return fixture.stateDirectory.resolve("workspace-revert-v1")
                .resolve(CodeDigests.sha256(fixture.workspace.toRealPath().toString()));
    }

    private AppProtocol.WorkspaceRevertParams failReceiptPublication(Fixture fixture) throws Exception {
        AppProtocol.WorkspaceRevertPreviewResult preview = fixture.service.preview(fixture.previewParams());
        AppProtocol.WorkspaceRevertParams original = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(),
                fixture.sessionId.value(), fixture.runId.value(), preview.previewDigest());
        Path receipts = fixture.stateDirectory.resolve("workspace-revert-v1")
                .resolve(CodeDigests.sha256(fixture.workspace.toRealPath().toString())).resolve("receipts");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(receipts).supportsFileAttributeView("posix"));
        Files.setPosixFilePermissions(receipts, PosixFilePermissions.fromString("r-x------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(receipts),
                    "This receipt failure scenario requires an unprivileged POSIX process");
            AppProtocol.WorkspaceRevertResult outcome = fixture.service.apply(original);
            assertThat(outcome.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.UNKNOWN);
            assertThat(Files.readString(fixture.workspace.resolve("src/value.txt"))).isEqualTo("before\n");
            assertThat(fixture.recoveryStore.read(fixture.sessionId)).isPresent();
        } finally {
            Files.setPosixFilePermissions(receipts, PosixFilePermissions.fromString("rwx------"));
        }
        return original;
    }

    @Test
    void missingCreationProofCannotDeleteExistingFileEvenWithAnEarlierPreview() throws Exception {
        Fixture f = fixture(null, "private note");
        var preview = f.service.preview(f.previewParams());
        var state = f.recoveryStore.read(f.sessionId).orElseThrow();
        f.recoveryStore.write(f.sessionId, new CodeDeliveryRecoveryState(
                state.originalFiles(), state.expectedFiles(), state.expectedWorkspaceDigest()));
        assertThat(f.service.preview(f.previewParams()).outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.UNAVAILABLE);
        var request = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), f.sessionId.value(),
                f.runId.value(), preview.previewDigest());
        assertThat(f.service.apply(request).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(Files.readString(f.workspace.resolve("src/value.txt"))).isEqualTo("private note");
        assertThat(f.recoveryStore.read(f.sessionId)).isPresent();
    }

    @Test
    void modeDriftAfterPreviewRefusesUndo() throws Exception {
        Fixture f = fixture("before", "after");
        var preview = f.service.preview(f.previewParams());
        Path file = f.workspace.resolve("src/value.txt");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
        var request = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), f.sessionId.value(),
                f.runId.value(), preview.previewDigest());
        assertThat(f.service.apply(request).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.STALE);
        assertThat(Files.readString(file)).isEqualTo("after");
    }

    private Fixture fixture(String before, String after) throws Exception {
        return fixture(before == null ? Map.of() : Map.of("src/value.txt", before),
                after == null ? Map.of() : Map.of("src/value.txt", after));
    }

    private Fixture fixture(Map<String, String> before, Map<String, String> after) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-" + UUID.randomUUID()));
        Files.createDirectories(workspace.resolve("src"));
        for (var file : after.entrySet()) {
            Files.writeString(workspace.resolve(file.getKey()), file.getValue());
        }
        Path state = Files.createDirectory(temporary.resolve("state-" + UUID.randomUUID()));
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
        SessionId sessionId = SessionId.of("session-revert");
        RunId runId = RunId.of("run-revert");
        Set<String> paths = new TreeSet<>(before.keySet());
        paths.addAll(after.keySet());
        Map<String, String> originals = new LinkedHashMap<>();
        Map<String, String> expected = new LinkedHashMap<>();
        List<CodeWorkspaceDiffEntry> entries = new ArrayList<>();
        for (String path : paths) {
            String oldSha = before.containsKey(path) ? CodeDigests.sha256(before.get(path)) : "absent";
            String newSha = after.containsKey(path) ? CodeDigests.sha256(after.get(path)) : "absent";
            originals.put(path, oldSha);
            expected.put(path, newSha);
            entries.add(new CodeWorkspaceDiffEntry(path, oldSha, newSha, -1, -1, "", "", 0, false,
                    CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED, "Authoritative patch artifact could not be retained"));
        }
        Map<String, Object> data = Map.ofEntries(Map.entry("status", "COMPLETED"),
                Map.entry("reasonCode", "code.completed"), Map.entry("runtimeTermination", "COMPLETED"),
                Map.entry("changeCount", entries.size()), Map.entry("changeEvidenceTruncated", false),
                Map.entry("verification", Map.of()), Map.entry("artifacts", List.of()),
                Map.entry("approvalReceipts", List.of()));
        ProductRunEvidenceStore evidenceStore = new ProductRunEvidenceStore(state, workspace);
        evidenceStore.write(
                new CodeSessionRunEvidence(sessionId, 2, runId, Instant.now(),
                        CodeSessionRunEvidence.TerminalType.COMPLETED, data, entries));
        ProductDeliveryRecoveryStore recoveryStore = new ProductDeliveryRecoveryStore(state, workspace);
        Map<String, String> originalModes = new LinkedHashMap<>(), expectedModes = new LinkedHashMap<>();
        for (String path : paths) {
            String mode = after.containsKey(path)
                    ? PosixFilePermissions.toString(Files.getPosixFilePermissions(workspace.resolve(path))) : "absent";
            originalModes.put(path, !before.containsKey(path) ? "absent" : after.containsKey(path) ? mode : "rwxr-xr-x");
            expectedModes.put(path, mode);
        }
        recoveryStore.write(sessionId, new CodeDeliveryRecoveryState(originals, expected, before, "f".repeat(64),
                originalModes, expectedModes));
        return new Fixture(workspace, state, evidenceStore, recoveryStore, sessionId, runId,
                new ProductWorkspaceRevertService(workspace, state, evidenceStore, recoveryStore));
    }

    private record Fixture(Path workspace, Path stateDirectory, ProductRunEvidenceStore evidenceStore,
            ProductDeliveryRecoveryStore recoveryStore, SessionId sessionId, RunId runId,
            ProductWorkspaceRevertService service) {
        private AppProtocol.WorkspaceRevertPreviewParams previewParams() {
            return new AppProtocol.WorkspaceRevertPreviewParams(sessionId.value(), runId.value());
        }
    }
}
