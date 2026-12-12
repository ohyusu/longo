package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class ProductRevertReceiptOwnershipTest {
    private static final String FILE = "src/value.txt";
    private static final String BEFORE = "before\n";
    private static final String AFTER = "after\n";
    @TempDir
    Path temporary;

    @Test
    void replayingAnOldReceiptPreservesDifferentRecoveryForALaterRun() throws Exception {
        Fixture fixture = revertedFixture();
        CodeDeliveryRecoveryState later = recovery("later task\n");
        publishLaterRun(fixture, later, "later task\n");

        var result = fixture.router().reconcile(fixture.params());

        assertThat(result.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED);
        assertThat(fixture.recovery().read(fixture.session())).contains(later);
        assertThat(Files.readString(fixture.workspace().resolve(FILE))).isEqualTo("later task\n");
    }

    @Test
    void equalCheckpointValuesDoNotMakeAnOldReceiptOwnALaterRun() throws Exception {
        Fixture fixture = revertedFixture();
        CodeDeliveryRecoveryState later = recovery(AFTER);
        assertThat(later).isEqualTo(fixture.originalRecovery());
        publishLaterRun(fixture, later, AFTER);

        var result = fixture.router().reconcile(fixture.params());

        assertThat(result.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED);
        assertThat(fixture.recovery().read(fixture.session())).contains(later);
        assertThat(Files.readString(fixture.workspace().resolve(FILE))).isEqualTo(AFTER);
    }

    @Test
    void aReceiptForTheCurrentRunStillRetiresItsExactLeftoverCheckpoint() throws Exception {
        Fixture fixture = revertedFixture();
        // Recreate the durable window after receipt publication but before checkpoint retirement.
        fixture.recovery().write(fixture.session(), fixture.originalRecovery());

        var result = fixture.router().reconcile(fixture.params());

        assertThat(result.outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED);
        assertThat(result.receipt()).singleElement()
            .satisfies(receipt -> assertThat(receipt.runId()).isEqualTo(fixture.params().runId()));
        assertThat(fixture.recovery().read(fixture.session())).isEmpty();
        assertThat(Files.readString(fixture.workspace().resolve(FILE))).isEqualTo(BEFORE);
    }

    private Fixture revertedFixture() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("workspace")).toRealPath();
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve(FILE), AFTER);
        Files.setPosixFilePermissions(workspace.resolve(FILE), PosixFilePermissions.fromString("rw-------"));
        Path state = Files.createDirectories(temporary.resolve("state"));
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
        SessionId session = SessionId.of("session-revert-owner");
        RunId run = RunId.of("run-revert-original");
        var sessions = new ProductSessionStore(state.resolve("sessions"), workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "fixture", "off", 1_024, ProductModelProfile.OutputBudgetMode.FIXED));
        append(sessions, session, run, 0);
        var evidence = new ProductRunEvidenceStore(state, workspace);
        var recoveryStore = new ProductDeliveryRecoveryStore(state, workspace);
        CodeDeliveryRecoveryState original = recovery(AFTER);
        writeEvidence(evidence, session, run, 2, original);
        recoveryStore.write(session, original);
        var router = new ProductWorkspaceRevertRouter(ignored -> ProductExecutionEnvironment.local(workspace),
                state, evidence, recoveryStore, sessions);
        var preview = router.preview(new AppProtocol.WorkspaceRevertPreviewParams(session.value(), run.value()));
        assertThat(preview.outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.READY);
        var params = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), session.value(),
                run.value(), preview.previewDigest());
        assertThat(router.apply(params).outcome()).isEqualTo(AppProtocol.WorkspaceRevertOutcome.REVERTED);
        assertThat(recoveryStore.read(session)).isEmpty();
        return new Fixture(workspace, session, sessions, evidence, recoveryStore, router, params, original);
    }

    private static void publishLaterRun(Fixture fixture, CodeDeliveryRecoveryState state, String text) throws Exception {
        RunId later = RunId.of("run-revert-later");
        append(fixture.sessions(), fixture.session(), later, 2);
        assertThat(fixture.sessions().head(fixture.session()).toCompletableFuture().join().version()).isEqualTo(4);
        Files.writeString(fixture.workspace().resolve(FILE), text);
        writeEvidence(fixture.evidence(), fixture.session(), later, 4, state);
        fixture.recovery().write(fixture.session(), state);
    }

    private static void append(ProductSessionStore sessions, SessionId session, RunId run, long version) {
        sessions.append(session, version, List.of(
                new SessionEntry(version + 1, run, AgentMessage.user(MessageId.of("user-" + version), "Task"),
                        Instant.EPOCH.plusSeconds(version + 1), Map.of()),
                new SessionEntry(version + 2, run, AgentMessage.assistant(MessageId.of("assistant-" + version),
                        "Settled", List.of()), Instant.EPOCH.plusSeconds(version + 2), Map.of())))
            .toCompletableFuture().join();
    }

    private static CodeDeliveryRecoveryState recovery(String text) {
        return new CodeDeliveryRecoveryState(Map.of(FILE, CodeDigests.sha256(BEFORE)),
                Map.of(FILE, CodeDigests.sha256(text)), Map.of(FILE, BEFORE), "f".repeat(64),
                Map.of(FILE, "rw-------"), Map.of(FILE, "rw-------"));
    }

    private static void writeEvidence(ProductRunEvidenceStore store, SessionId session, RunId run,
            long version, CodeDeliveryRecoveryState state) {
        var diff = new CodeWorkspaceDiffEntry(FILE, state.originalFiles().get(FILE), state.expectedFiles().get(FILE),
                -1, -1, "", "", 0, false, CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED,
                "Fixture retains exact file facts");
        Map<String, Object> data = Map.ofEntries(Map.entry("status", "COMPLETED"),
                Map.entry("reasonCode", "code.completed"), Map.entry("runtimeTermination", "COMPLETED"),
                Map.entry("changeCount", 1), Map.entry("changeEvidenceTruncated", false),
                Map.entry("verification", Map.of()), Map.entry("artifacts", List.of()),
                Map.entry("approvalReceipts", List.of()));
        store.write(new CodeSessionRunEvidence(session, version, run, Instant.EPOCH.plusSeconds(version),
                CodeSessionRunEvidence.TerminalType.COMPLETED, data, List.of(diff)));
    }

    private record Fixture(Path workspace, SessionId session, ProductSessionStore sessions,
            ProductRunEvidenceStore evidence, ProductDeliveryRecoveryStore recovery, ProductWorkspaceRevertRouter router,
            AppProtocol.WorkspaceRevertParams params, CodeDeliveryRecoveryState originalRecovery) {}
}
