package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedIdentity;
import io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkspaceVerificationFailureTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {".", "module-a", "module-a/subtree"})
    void overlappingFailureRemovesEligibilityWithoutDeletingOriginalFacts(String failedScope) throws Exception {
        Fixture fixture = fixture();
        passed(fixture, "a".repeat(64), "module-a");
        fixture.evidence().command(command("b".repeat(64), false, true, "SETTLED", failedScope));
        assertUnavailable(fixture.evidence(), fixture.paths());
        WorkspaceEvidence restored = WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(), FaultInjector.NONE);
        assertUnavailable(restored, fixture.paths());
        assertThat(restored.productSnapshot(fixture.paths()).commands()).hasSize(2);
        assertThat(restored.persistentState().verifiedCommandDigest()).isEqualTo("a".repeat(64));
        assertThat(restored.productSnapshot(fixture.paths()).commands().get(0))
            .containsEntry("exitCode", 0);
    }

    @Test
    void unrelatedScopeFailureDoesNotInvalidateTheSelectedVerification() throws Exception {
        Fixture fixture = fixture();
        passed(fixture, "a".repeat(64), "module-a");
        fixture.evidence().command(command("b".repeat(64), false, true, "SETTLED", "module-a-other"));
        assertThat(fixture.evidence().productSnapshot(fixture.paths()).verificationRelation()).isEqualTo("CURRENT");
    }

    @Test
    void diagnosticFailureDoesNotBecomeVerificationAuthority() throws Exception {
        Fixture fixture = fixture();
        passed(fixture, "a".repeat(64), ".");
        fixture.evidence().command(command("b".repeat(64), false, false, "SETTLED", "."));
        assertThat(fixture.evidence().productSnapshot(fixture.paths()).verificationRelation()).isEqualTo("CURRENT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED_BEFORE_DISPATCH", "UNKNOWN_AFTER_DISPATCH"})
    void unexecutedOrUncertainAttemptDoesNotRewriteTheKnownSuccess(String stage) throws Exception {
        Fixture fixture = fixture();
        passed(fixture, "a".repeat(64), ".");
        fixture.evidence().command(command("b".repeat(64), false, true, stage, "."));
        assertThat(fixture.evidence().productSnapshot(fixture.paths()).verificationRelation()).isEqualTo("CURRENT");
        // UNKNOWN remains in the original command and is separately dominant in the product outcome.
        assertThat(fixture.evidence().productSnapshot(fixture.paths()).commands().get(1))
            .containsEntry("settlement", Map.of("stage", stage));
    }

    @Test
    void anOlderPreparedFailureSettlingLateDoesNotOverrideANewerSuccess() throws Exception {
        Fixture fixture = fixture();
        PreparedIdentity identity = new PreparedIdentity("c".repeat(64), "sha256:" + "d".repeat(64), "b".repeat(64));
        fixture.evidence().beginPreparedCommand(identity);
        passed(fixture, "a".repeat(64), ".");
        fixture.evidence().finishPreparedCommand(new PreparedObservation(identity.occurrenceDigest(),
            identity.preparedCallRef(), identity.commandDigest(), "FINISHED",
            Optional.of(ToolResult.failure("test.failed", "Original verification failed")), true),
            command(identity.commandDigest(), false, true, "SETTLED", "."));
        WorkspaceEvidence restored = WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(), FaultInjector.NONE);
        assertThat(restored.productSnapshot(fixture.paths()).verificationRelation()).isEqualTo("CURRENT");
        assertThat(restored.productSnapshot(fixture.paths()).commands()).hasSize(2);
    }

    @Test
    void aLaterPreparedFailureIsObservedWithoutASecondMutableQualificationRecord() throws Exception {
        Fixture fixture = fixture();
        passed(fixture, "a".repeat(64), ".");
        PreparedIdentity identity = new PreparedIdentity("c".repeat(64), "sha256:" + "d".repeat(64), "b".repeat(64));
        fixture.evidence().beginPreparedCommand(identity);
        fixture.evidence().finishPreparedCommand(new PreparedObservation(identity.occurrenceDigest(),
            identity.preparedCallRef(), identity.commandDigest(), "FINISHED",
            Optional.of(ToolResult.failure("test.failed", "Original verification failed")), true),
            command(identity.commandDigest(), false, true, "SETTLED", "."));
        assertUnavailable(fixture.evidence(), fixture.paths());
        passed(fixture, "a".repeat(64), ".");
        assertThat(fixture.evidence().productSnapshot(fixture.paths()).verificationRelation()).isEqualTo("CURRENT");
        assertThat(fixture.evidence().productSnapshot(fixture.paths()).commands()).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"module-a", "module-b"})
    void zeroExitTestFailureSupersedesOnlyAnOverlappingSuccessAfterPreparedRecovery(String failedScope) throws Exception {
        Fixture f = fixture();
        String prior = "a".repeat(64);
        passed(f, prior, "module-a");
        var id = new PreparedIdentity("c".repeat(64), "sha256:" + "d".repeat(64), "b".repeat(64));
        f.evidence().beginPreparedCommand(id);
        var receipt = Map.<String, Object>of("commandDigest", id.commandDigest(), "exitCode", 0,
                "failure", "Current report confirms failure", "settlement", Map.of("stage", "SETTLED"),
                "verification", Map.of("candidate", true, "accepted", false, "kind", "MAVEN",
                        "reasonCode", "MAVEN_FAILSAFE_TEST_FAILURE", "scopePaths", List.of(failedScope)));
        f.evidence().finishPreparedCommand(new PreparedObservation(id.occurrenceDigest(), id.preparedCallRef(),
                id.commandDigest(), "FINISHED", Optional.of(ToolResult.failure("code.command-verification-failed",
                        "Current report confirms failure")), true), receipt);
        var restored = WorkspaceEvidenceCheckpoint.open(f.paths(), f.artifacts(), FaultInjector.NONE);
        assertThat(restored.productSnapshot(f.paths()).verificationRelation())
                .isEqualTo(failedScope.equals("module-a") ? "NONE" : "CURRENT");
        var resumed = new Fixture(f.paths(), f.artifacts(), restored);
        passed(resumed, prior, "module-a");
        assertThat(restored.productSnapshot(f.paths()).verificationRelation()).isEqualTo("CURRENT");
    }

    private static void assertUnavailable(WorkspaceEvidence evidence, WorkspacePaths paths) {
        WorkspaceEvidence.ProductSnapshot snapshot = evidence.productSnapshot(paths);
        assertThat(snapshot.verificationRelation()).isEqualTo("NONE");
        assertThat(snapshot.verifiedCommandDigest()).isEmpty();
        assertThat(snapshot.verifiedScopePaths()).isEmpty();
    }

    private static void passed(Fixture fixture, String digest, String scope) {
        fixture.evidence().command(command(digest, true, true, "SETTLED", scope),
            WorkspaceEvidence.captureTree(fixture.paths(), fixture.artifacts(), FaultInjector.NONE), true,
            digest, "MAVEN", List.of(scope));
    }

    private static Map<String, Object> command(String digest, boolean accepted, boolean candidate, String stage,
            String scope) {
        return Map.of("commandDigest", digest, "exitCode", accepted ? 0 : 1,
            "settlement", Map.of("stage", stage),
            "verification", Map.of("candidate", candidate, "accepted", accepted, "kind", "MAVEN",
                "reasonCode", accepted ? "VERIFICATION_ACCEPTED" : "RECOGNIZED_VALIDATION_COMMAND",
                "scopePaths", List.of(scope)));
    }

    private Fixture fixture() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Files.writeString(root.resolve("source.txt"), "source\n");
        WorkspacePaths paths = WorkspacePaths.open(root);
        return new Fixture(paths, artifacts, WorkspaceEvidenceCheckpoint.open(paths, artifacts, FaultInjector.NONE));
    }

    private record Fixture(WorkspacePaths paths, Path artifacts, WorkspaceEvidence evidence) {}
}
