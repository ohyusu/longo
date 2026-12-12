package io.github.ohyusu.longo.producthost.delivery;

import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProductGitDeliveryServiceTest {
    @TempDir
    Path temporary;

    @Test
    void preservesSshUriStructureWhileRemovingOnlyTheUserInfo() {
        Map<String, String> locations = Map.of("git@github.com:owner/repository.git", "github.com:owner/repository.git",
                "ssh://git@github.com/owner/repository.git", "ssh://github.com/owner/repository.git",
                "ssh://git@github.com:2222/owner/repository.git", "ssh://github.com:2222/owner/repository.git",
                "https://github.com/owner/repository.git", "https://github.com/owner/repository.git");
        locations.forEach((endpoint, expected) -> assertThat(ProductGitDeliveryService.safeRemoteLocation(endpoint))
            .as(endpoint)
            .isEqualTo(expected));
    }

    @Test
    void previewsCommitsAndReconcilesOneExactVerifiedRunWithoutPollutingTheMessage() throws Exception {
        Fixture fixture =
                fixture("class OrderService { int retries = 2; }\n", "class OrderService { int retries = 3; }\n", true);
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        assertThat(preview.branch()).isEqualTo("main");
        assertThat(preview.files()).extracting(AppProtocol.GitDeliveryFile::path).containsExactly(
                "src/OrderService.java");
        assertThat(git(fixture.repository, "diff", "--cached", "--name-only")).isBlank();

        ProductGitDeliveryService.DeliveryRun delivered =
                new ProductGitDeliveryService.DeliveryRun(fixture.sessionId, fixture.runId);
        assertThat(fixture.service.committedRuns(Set.of(delivered))).isEmpty();

        String operationId = UUID.randomUUID().toString();
        AppProtocol.GitDeliveryCommitParams commit = new AppProtocol.GitDeliveryCommitParams(operationId,
                fixture.sessionId.value(), fixture.runId.value(), preview.headOid(), preview.treeOid(),
                preview.previewDigest(), "Fix retry context propagation");
        AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(commit);

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
        AppProtocol.GitCommitReceipt receipt = result.receipt().get(0);
        assertThat(receipt.operationId()).isEqualTo(operationId);
        assertThat(git(fixture.repository, "diff", "--cached", "--name-only")).isBlank();
        assertThat(git(fixture.repository, "log", "-1", "--format=%B").strip()).isEqualTo(
                "Fix retry context propagation");
        assertThat(git(fixture.repository, "cat-file", "-p", receipt.commitOid()))
            .contains("compileflow-operation " + operationId)
            .contains("compileflow-session-sha256 ")
            .contains("compileflow-run-sha256 ");
        assertThat(git(fixture.repository, "status", "--porcelain=v1")).isBlank();
        assertThat(fixture.service.committedRuns(Set.of(delivered))).containsExactly(delivered);
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).contains(fixture.recoveryState);

        ProductGitDeliveryService restarted = new ProductGitDeliveryService(fixture.repository, fixture.evidenceStore,
                Optional.empty(), AppProtocol.GitDeliveryTargetKind.LOCAL);
        assertThat(restarted.committedRuns(Set.of(delivered))).containsExactly(delivered);
        assertThat(restarted.reconcile(commit).outcome()).isEqualTo(
                AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED);
        assertThat(fixture.recoveryStore.read(fixture.sessionId)).contains(fixture.recoveryState);
        assertThat(restarted.preview(fixture.previewParams()).outcome())
            .isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.ALREADY_COMMITTED);
        Files.writeString(fixture.repository.resolve("src/OrderService.java"), "later local work\n");
        git(fixture.repository, "add", "src/OrderService.java");
        assertThat(restarted.reconcile(commit).receipt()).containsExactly(receipt);
    }

    @Test
    void publishingPreservesIndependentStagingAndTheBranchNameWhenATagHasTheSameName() throws Exception {
        Fixture fixture = fixture("before\n", "reviewed\n", true);
        Path repository = fixture.repository();
        git(repository, "tag", "main", "HEAD");
        Files.writeString(repository.resolve("src/OrderService.java"), "independent staging\n");
        git(repository, "add", "--", "src/OrderService.java");
        Files.writeString(repository.resolve("src/OrderService.java"), "reviewed\n");

        var receipt = commit(fixture, "Reviewed change");

        assertThat(receipt.branch()).isEqualTo("main");
        assertThat(git(repository, "rev-parse", "refs/heads/main").strip()).isEqualTo(receipt.commitOid());
        assertThat(git(repository, "show", ":src/OrderService.java")).isEqualTo("independent staging\n");
        assertThat(Files.readString(repository.resolve("src/OrderService.java"))).isEqualTo("reviewed\n");
    }

    @Test
    void aTagOrRemoteTrackingRefAloneCannotConfirmAnOriginalAfterCheckout() throws Exception {
        Fixture fixture = fixture("before\n", "reviewed\n", true);
        var preview = fixture.service.preview(fixture.previewParams());
        var original = new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                fixture.runId.value(), preview.headOid(), preview.treeOid(), preview.previewDigest(), "Reviewed change");
        var receipt = fixture.service.commit(original).receipt().get(0);
        Path repository = fixture.repository();
        git(repository, "switch", "-c", "other", preview.headOid());
        assertThat(fixture.service.reconcile(original).receipt()).containsExactly(receipt);

        git(repository, "tag", "archived-review", receipt.commitOid());
        git(repository, "update-ref", "refs/remotes/origin/archived-review", receipt.commitOid());
        git(repository, "branch", "-D", "main");
        var absent = fixture.service.reconcile(original);
        assertThat(absent.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.UNKNOWN);
        assertThat(absent.receipt()).isEmpty();
    }

    @Test
    void emptyPreviewDigestCannotDispatchAFreshCommit() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        String head = git(fixture.repository, "rev-parse", "HEAD");
        byte[] workspace = Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"));

        AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(new AppProtocol.GitDeliveryCommitParams(
                UUID.randomUUID().toString(), fixture.sessionId.value(), fixture.runId.value(), preview.headOid(),
                preview.treeOid(), "", preview.suggestedMessage()));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED);
        assertThat(result.reasonCode()).isEqualTo("git.operation-not-dispatched");
        assertThat(result.receipt()).isEmpty();
        assertThat(git(fixture.repository, "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"))).isEqualTo(workspace);
    }

    @Test
    void emptyPreviewDigestCannotSubstituteAnotherOperationForTheSameRun() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        AppProtocol.GitDeliveryCommitResult committed = fixture.service.commit(new AppProtocol.GitDeliveryCommitParams(
                UUID.randomUUID().toString(), fixture.sessionId.value(), fixture.runId.value(), preview.headOid(),
                preview.treeOid(), preview.previewDigest(), preview.suggestedMessage()));
        assertThat(committed.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
        AppProtocol.GitCommitReceipt receipt = committed.receipt().get(0);
        String head = git(fixture.repository, "rev-parse", "HEAD");
        byte[] workspace = Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"));

        AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(new AppProtocol.GitDeliveryCommitParams(
                UUID.randomUUID().toString(), fixture.sessionId.value(), fixture.runId.value(), receipt.parentOid(),
                receipt.treeOid(), "", receipt.message()));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED);
        assertThat(result.reasonCode()).isEqualTo("git.operation-not-dispatched");
        assertThat(result.receipt()).isEmpty();
        assertThat(git(fixture.repository, "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"))).isEqualTo(workspace);
    }

    @Test
    void emptyPreviewDigestResumesOnlyTheExactRetainedReceipt() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        AppProtocol.GitDeliveryCommitResult committed = fixture.service.commit(new AppProtocol.GitDeliveryCommitParams(
                UUID.randomUUID().toString(), fixture.sessionId.value(), fixture.runId.value(), preview.headOid(),
                preview.treeOid(), preview.previewDigest(), preview.suggestedMessage()));
        assertThat(committed.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
        AppProtocol.GitCommitReceipt receipt = committed.receipt().get(0);
        String head = git(fixture.repository, "rev-parse", "HEAD");
        byte[] workspace = Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"));

        AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(new AppProtocol.GitDeliveryCommitParams(
                receipt.operationId(), receipt.sessionId(), receipt.runId(), receipt.parentOid(), receipt.treeOid(), "",
                receipt.message()));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED);
        assertThat(result.receipt()).containsExactly(receipt);
        assertThat(git(fixture.repository, "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"))).isEqualTo(workspace);
    }

    @Test
    void emptyPreviewDigestReconciliationCannotSubstituteAnotherOperationForTheSameRun() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        AppProtocol.GitDeliveryCommitResult committed = fixture.service.commit(new AppProtocol.GitDeliveryCommitParams(
                UUID.randomUUID().toString(), fixture.sessionId.value(), fixture.runId.value(), preview.headOid(),
                preview.treeOid(), preview.previewDigest(), preview.suggestedMessage()));
        assertThat(committed.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
        AppProtocol.GitCommitReceipt receipt = committed.receipt().get(0);
        String head = git(fixture.repository, "rev-parse", "HEAD");
        byte[] workspace = Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"));

        AppProtocol.GitDeliveryCommitResult result = fixture.service.reconcile(new AppProtocol.GitDeliveryCommitParams(
                UUID.randomUUID().toString(), fixture.sessionId.value(), fixture.runId.value(), receipt.parentOid(),
                receipt.treeOid(), "", receipt.message()));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED);
        assertThat(result.reasonCode()).isEqualTo("git.operation-not-dispatched");
        assertThat(result.receipt()).isEmpty();
        assertThat(git(fixture.repository, "rev-parse", "HEAD")).isEqualTo(head);
        assertThat(Files.readAllBytes(fixture.repository.resolve("src/OrderService.java"))).isEqualTo(workspace);
    }

    @Test
    void rejectsPreTaskContentOnAReviewedPathInsteadOfCommittingTooMuch() throws Exception {
        Fixture preexisting = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", false);
        AppProtocol.GitDeliveryPreviewResult dirtyBaseline = preexisting.service.preview(preexisting.previewParams());
        assertThat(dirtyBaseline.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE);
        assertThat(dirtyBaseline.reasonCode()).isEqualTo("git.preexisting-path-change");
    }

    @Test
    void commitsOnlyReviewedPathsWhilePreservingUnrelatedLocalAndStagedWork() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        Path staged = fixture.repository.resolve("staged.txt");
        Path unstaged = fixture.repository.resolve("unstaged.txt");
        Files.writeString(staged, "staged baseline\n");
        Files.writeString(unstaged, "unstaged baseline\n");
        git(fixture.repository, "add", "--", "staged.txt", "unstaged.txt");
        git(fixture.repository, "commit", "-m", "add unrelated fixtures");
        Files.writeString(staged, "user staged work\n");
        git(fixture.repository, "add", "--", "staged.txt");
        Files.writeString(unstaged, "user unstaged work\n");
        Files.writeString(fixture.repository.resolve("untracked.txt"), "user untracked work\n");

        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        assertThat(preview.files()).extracting(AppProtocol.GitDeliveryFile::path).containsExactly(
                "src/OrderService.java");

        AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(
                new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                        fixture.runId.value(), preview.headOid(), preview.treeOid(), preview.previewDigest(),
                        "Commit only reviewed work"));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
        assertThat(git(fixture.repository, "diff", "--cached", "--name-only", "--", "src/OrderService.java")).isBlank();
        assertThat(git(fixture.repository, "show", "--format=", "--name-only", "HEAD").strip())
            .isEqualTo("src/OrderService.java");
        assertThat(git(fixture.repository, "diff", "--cached", "--name-only").strip()).isEqualTo("staged.txt");
        assertThat(git(fixture.repository, "diff", "--name-only").strip()).isEqualTo("unstaged.txt");
        assertThat(git(fixture.repository, "ls-files", "--others", "--exclude-standard").strip()).isEqualTo(
                "untracked.txt");
        assertThat(Files.readString(staged)).isEqualTo("user staged work\n");
        assertThat(Files.readString(unstaged)).isEqualTo("user unstaged work\n");
    }

    @Test
    void commitsALiteralBracketedPathAndPreservesAMatchingStagedSibling() throws Exception {
        String reviewedPath = "src/[id].java";
        Fixture fixture = fixture("before\n", "reviewed\n", true, true, reviewedPath);
        Path repository = fixture.repository();
        Files.writeString(repository.resolve("src/i.java"), "independent\n");
        git(repository, "add", "--", "src/i.java");

        var preview = fixture.service().preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);
        var receipt = commit(fixture, "Commit the bracketed filename");

        assertThat(git(repository, "diff-tree", "--no-commit-id", "--name-only", "-r", receipt.commitOid()).strip())
                .isEqualTo(reviewedPath);
        assertThat(git(repository, "diff", "--cached", "--name-only").strip()).isEqualTo("src/i.java");
        assertThat(git(repository, "show", ":src/i.java")).isEqualTo("independent\n");
    }

    @Test
    void turnsPostPreviewDriftIntoKnownStaleWithoutCreatingACommit() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        String originalHead = preview.headOid();
        Files.writeString(fixture.repository.resolve("src/OrderService.java"), "class A { int value = 3; }\n");

        AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(
                new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                        fixture.runId.value(), preview.headOid(), preview.treeOid(), preview.previewDigest(),
                        "Update value"));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.STALE);
        assertThat(result.reasonCode()).isEqualTo("git.workspace-drifted");
        assertThat(git(fixture.repository, "rev-parse", "HEAD").strip()).isEqualTo(originalHead);
    }

    @Test
    void blocksDeliveryWhileAStashConflictRemainsInTheIndex() throws Exception {
        Fixture fixture = fixture("before\n", "reviewed\n", true);
        Path repository = fixture.repository();
        Path sibling = repository.resolve("conflicted.txt");
        Files.writeString(sibling, "original\n");
        git(repository, "add", "--", "conflicted.txt");
        git(repository, "commit", "-m", "Add sibling");
        Files.writeString(sibling, "stashed\n");
        git(repository, "stash", "push", "--", "conflicted.txt");
        Files.writeString(sibling, "concurrent\n");
        git(repository, "add", "--", "conflicted.txt");
        git(repository, "commit", "-m", "Modify sibling");
        var original = fixture.service().preview(fixture.previewParams());
        assertThat(original.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.READY);

        assertThatThrownBy(() -> git(repository, "stash", "apply")).isInstanceOf(IllegalStateException.class);
        String unmerged = git(repository, "ls-files", "--unmerged");
        assertThat(unmerged).contains("conflicted.txt");
        var preview = fixture.service().preview(fixture.previewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE);
        assertThat(preview.reasonCode()).isEqualTo("git.conflicts-present");
        var result = fixture.service().commit(new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(),
                fixture.sessionId().value(), fixture.runId().value(), original.headOid(), original.treeOid(),
                original.previewDigest(), "Reviewed change"));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.STALE);
        assertThat(result.reasonCode()).isEqualTo("git.conflicts-present");
        assertThat(git(repository, "rev-parse", "HEAD").strip()).isEqualTo(original.headOid());
        assertThat(git(repository, "ls-files", "--unmerged")).isEqualTo(unmerged);
    }

    @Test
    void rejectsCandidateBlobWhoseBytesDifferFromRetainedEvidence() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\r\n", true);
        Files.writeString(fixture.repository.resolve(".git/info/attributes"), "src/OrderService.java text\n");
        String originalHead = git(fixture.repository, "rev-parse", "HEAD").strip();

        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE);
        assertThat(preview.reasonCode()).isEqualTo("git.candidate-content-mismatch");
        assertThat(git(fixture.repository, "rev-parse", "HEAD").strip()).isEqualTo(originalHead);
        assertThat(git(fixture.repository, "diff", "--cached", "--name-only")).isBlank();
        assertThat(Files.readString(fixture.repository.resolve("src/OrderService.java")))
            .isEqualTo("class A { int value = 2; }\r\n");
    }

    @Test
    void requiresAdmittedCurrentVerificationBeforeOfferingCommit() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true, false);

        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE);
        assertThat(preview.reasonCode()).isEqualTo("git.run-not-deliverable");
    }

    @Test
    void rejectsDeliveryForARepositoryWithExecutableLocalFilters() throws Exception {
        Path repository = Files.createTempDirectory(temporary, "filtered-repository-");
        git(repository, "init", "-b", "main");
        git(repository, "config", "filter.hostile.clean", "run-hostile-filter");
        Path state = Files.createTempDirectory(temporary, "filtered-state-");

        assertThat(ProductGitDeliveryService.supported(repository)).isFalse();
        assertThatThrownBy(() -> new ProductGitDeliveryService(repository,
                new ProductRunEvidenceStore(state, repository), Optional.empty(), AppProtocol.GitDeliveryTargetKind.LOCAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("does not support repository-configured Git filters");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void previewsPushesAndReconcilesOneExactCommitAgainstRemoteTruth(boolean branchExists) throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitCommitReceipt commit = commit(fixture, "Publish reviewed task");
        Path remote = Files.createTempDirectory(temporary, "remote-");
        git(remote, "init", "--bare");
        git(fixture.repository, "remote", "add", "origin", remote.toString());

        if (branchExists) git(fixture.repository, "push", "origin", commit.parentOid() + ":refs/heads/main");
        AppProtocol.GitPushPreviewResult preview = fixture.service.previewPush(fixture.pushPreviewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.READY);
        assertThat(preview.remote()).isEqualTo("origin");
        assertThat(preview.remoteLocation()).isEqualTo(remote.toString());
        assertThat(preview.branch()).isEqualTo("main");
        assertThat(preview.remoteRef()).isEqualTo("refs/heads/main");
        assertThat(preview.localOid()).isEqualTo(commit.commitOid());
        assertThat(preview.remoteOid()).isEqualTo(branchExists ? commit.parentOid() : "");

        AppProtocol.GitPushParams params = pushParams(fixture, preview);
        AppProtocol.GitPushResult pushed = fixture.service.push(params);
        assertThat(pushed.outcome()).isEqualTo(AppProtocol.GitPushOutcome.PUSHED);
        assertThat(pushed.currentRemoteOid()).isEqualTo(commit.commitOid());
        assertThat(git(remote, "rev-parse", "refs/heads/main").strip()).isEqualTo(commit.commitOid());

        AppProtocol.GitPushPreviewResult already = fixture.service.previewPush(fixture.pushPreviewParams());
        assertThat(already.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.ALREADY_PUSHED);
        assertThat(already.receipt()).hasSize(1);
        var reopened = new ProductGitDeliveryService(fixture.repository, fixture.evidenceStore, Optional.empty(),
                AppProtocol.GitDeliveryTargetKind.LOCAL);
        for (var result : List.of(reopened.push(params), reopened.reconcilePush(params))) {
            assertThat(result.outcome()).isEqualTo(AppProtocol.GitPushOutcome.ALREADY_PUSHED);
            var receipt = result.receipt().get(0);
            assertThat(receipt.commitOid()).isEqualTo(commit.commitOid());
            assertThat(receipt.previousRemoteOid()).isEqualTo(params.expectedRemoteOid());
            assertThat(receipt.remoteLocation()).isEqualTo(params.remoteLocation());
        }
        git(fixture.repository, "checkout", "-b", "later-local-work");
        git(fixture.repository, "commit", "--allow-empty", "-m", "Continue local work");
        assertThat(reopened.reconcilePush(params).outcome()).isEqualTo(AppProtocol.GitPushOutcome.ALREADY_PUSHED);
    }

    @Test
    void aMatchingOidOnAnotherRemoteCannotSettleTheOriginalPush() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitCommitReceipt commit = commit(fixture, "Publish reviewed task");
        Path original = Files.createTempDirectory(temporary, "original-");
        Path other = Files.createTempDirectory(temporary, "other-");
        git(original, "init", "--bare");
        git(other, "init", "--bare");
        git(fixture.repository, "remote", "add", "origin", original.toString());
        var params = pushParams(fixture, fixture.service.previewPush(fixture.pushPreviewParams()));

        git(fixture.repository, "push", other.toString(), commit.commitOid() + ":refs/heads/main");
        git(fixture.repository, "remote", "set-url", "origin", other.toString());
        var repeat = fixture.service.push(params);
        assertThat(repeat.outcome()).isEqualTo(AppProtocol.GitPushOutcome.STALE);
        assertThat(repeat.receipt()).isEmpty();
        var reconcile = fixture.service.reconcilePush(params);
        assertThat(reconcile.outcome()).isEqualTo(AppProtocol.GitPushOutcome.UNKNOWN);
        assertThat(reconcile.receipt()).isEmpty();
        assertThat(git(original, "for-each-ref", "--format=%(objectname)", "refs/heads/main")).isEmpty();
        assertThat(git(other, "rev-parse", "refs/heads/main").strip()).isEqualTo(commit.commitOid());
    }

    @Test
    void refusesAStalePushPreviewWhenTheRemoteBranchMoves() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitCommitReceipt commit = commit(fixture, "Publish reviewed task");
        Path remote = Files.createTempDirectory(temporary, "remote-race-");
        git(remote, "init", "--bare");
        git(fixture.repository, "remote", "add", "origin", remote.toString());
        git(fixture.repository, "push", "origin", commit.parentOid() + ":refs/heads/main");
        AppProtocol.GitPushPreviewResult preview = fixture.service.previewPush(fixture.pushPreviewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.READY);

        Path competing = Files.createTempDirectory(temporary, "competing-");
        git(competing, "clone", remote.toString(), ".");
        git(competing, "config", "user.name", "Competing User");
        git(competing, "config", "user.email", "competing@example.test");
        git(competing, "checkout", "main");
        Files.writeString(competing.resolve("competing.txt"), "remote race\n");
        git(competing, "add", "competing.txt");
        git(competing, "commit", "-m", "competing change");
        git(competing, "push", "origin", "main");
        String competingOid = git(remote, "rev-parse", "refs/heads/main").strip();

        AppProtocol.GitPushResult result = fixture.service.push(pushParams(fixture, preview));
        assertThat(result.outcome()).isEqualTo(AppProtocol.GitPushOutcome.STALE);
        assertThat(result.reasonCode()).isEqualTo("git.push-preview-stale");
        assertThat(git(remote, "rev-parse", "refs/heads/main").strip()).isEqualTo(competingOid);
    }

    @Test
    void refusesRepositoryOwnedExecutableRemoteConfiguration() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        commit(fixture, "Publish reviewed task");
        Path remote = Files.createTempDirectory(temporary, "unsafe-remote-");
        git(remote, "init", "--bare");
        git(fixture.repository, "remote", "add", "origin", remote.toString());
        git(fixture.repository, "config", "credential.helper", "!run-repository-code");

        AppProtocol.GitPushPreviewResult preview = fixture.service.previewPush(fixture.pushPreviewParams());

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.UNAVAILABLE);
        assertThat(preview.reasonCode()).isEqualTo("git.push-config-unsafe");
        assertThat(Files.exists(remote.resolve("refs/heads/main"))).isFalse();
    }

    @Test
    @Timeout(30)
    void refusesExplicitRemoteHelpersAtThePublicPushPreviewBoundary() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        commit(fixture, "Publish reviewed task");
        String endpoint = "cfareviewhelper::fixture";
        git(fixture.repository, "remote", "add", "origin", endpoint);
        // Deny this probe protocol inside Git as well: the red case must not execute a helper.
        git(fixture.repository, "config", "protocol.cfareviewhelper.allow", "never");
        assertThat(git(fixture.repository, "remote", "get-url", "--push", "origin").strip())
            .isEqualTo(endpoint);

        AppProtocol.GitPushPreviewResult preview = fixture.service.previewPush(fixture.pushPreviewParams());

        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.UNAVAILABLE);
        assertThat(preview.reasonCode()).isEqualTo("git.push-remote-unsafe");
    }

    @Test
    void preservesConfirmedLocalRefRejection() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        Path lock = fixture.repository.resolve(".git/refs/heads/main.lock");
        Files.createFile(lock);
        try {
            AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(
                    new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                            fixture.runId.value(), preview.headOid(), preview.treeOid(), preview.previewDigest(),
                            "Rejected reviewed task"));
            assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED);
            assertThat(result.reasonCode()).isEqualTo("git.ref-update-rejected");
            assertThat(git(fixture.repository, "rev-parse", "HEAD").strip()).isEqualTo(preview.headOid());
        } finally {
            Files.delete(lock);
        }
    }

    @Test
    void anExactRemoteLeaseCannotReplaceDivergedHistory() throws Exception {
        Fixture fixture = fixture("class A {}\n", "class A { int reviewed; }\n", true);
        var reviewed = commit(fixture, "Reviewed change");
        Path remote = Files.createDirectory(temporary.resolve("diverged.git"));
        git(remote, "init", "--bare");
        git(fixture.repository, "remote", "add", "origin", remote.toString());
        git(fixture.repository, "checkout", "-b", "other-work", reviewed.parentOid());
        git(fixture.repository, "commit", "--allow-empty", "-m", "Concurrent work");
        String other = git(fixture.repository, "rev-parse", "HEAD").strip();
        git(fixture.repository, "push", "origin", other + ":refs/heads/main");
        git(fixture.repository, "checkout", "main");

        var preview = fixture.service.previewPush(fixture.pushPreviewParams());
        assertThat(preview.outcome()).isEqualTo(AppProtocol.GitPushPreviewOutcome.READY);
        assertThat(preview.remoteOid()).isEqualTo(other);
        var result = fixture.service.push(pushParams(fixture, preview));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitPushOutcome.NOT_PUSHED);
        assertThat(result.receipt()).isEmpty();
        assertThat(git(remote, "rev-parse", "refs/heads/main").strip()).isEqualTo(other);
    }

    @Test
    void preservesConfirmedRemoteRefRejection() throws Exception {
        Fixture fixture = fixture("class A { int value = 1; }\n", "class A { int value = 2; }\n", true);
        AppProtocol.GitCommitReceipt commit = commit(fixture, "Publish reviewed task");
        Path remote = Files.createTempDirectory(temporary, "checked-out-remote-");
        git(remote, "clone", fixture.repository.toString(), ".");
        git(remote, "reset", "--hard", commit.parentOid());
        git(remote, "config", "receive.denyCurrentBranch", "refuse");
        git(fixture.repository, "remote", "add", "origin", remote.toString());
        AppProtocol.GitPushPreviewResult preview = fixture.service.previewPush(fixture.pushPreviewParams());

        AppProtocol.GitPushResult result = fixture.service.push(pushParams(fixture, preview));

        assertThat(result.outcome()).isEqualTo(AppProtocol.GitPushOutcome.NOT_PUSHED);
        assertThat(result.reasonCode()).isEqualTo("git.push-rejected");
        assertThat(git(remote, "rev-parse", "refs/heads/main").strip()).isEqualTo(commit.parentOid());
    }

    AppProtocol.GitCommitReceipt commit(Fixture fixture, String message) {
        AppProtocol.GitDeliveryPreviewResult preview = fixture.service.preview(fixture.previewParams());
        AppProtocol.GitDeliveryCommitResult result = fixture.service.commit(
                new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                        fixture.runId.value(), preview.headOid(), preview.treeOid(), preview.previewDigest(), message));
        assertThat(result.outcome()).isEqualTo(AppProtocol.GitDeliveryCommitOutcome.COMMITTED);
        return result.receipt().get(0);
    }

    static AppProtocol.GitPushParams pushParams(Fixture fixture, AppProtocol.GitPushPreviewResult preview) {
        return new AppProtocol.GitPushParams(UUID.randomUUID().toString(), fixture.sessionId.value(),
                fixture.runId.value(), preview.remote(), preview.remoteLocation(), preview.branch(), preview.remoteRef(),
                preview.localOid(), preview.remoteOid(), preview.previewDigest());
    }

    Fixture fixture(String headContent, String currentContent, boolean cleanBaseline) throws Exception {
        return fixture(headContent, currentContent, cleanBaseline, true);
    }

    private Fixture fixture(String headContent, String currentContent, boolean cleanBaseline, boolean admitted)
            throws Exception {
        return fixture(headContent, currentContent, cleanBaseline, admitted, "src/OrderService.java");
    }

    private Fixture fixture(String headContent, String currentContent, boolean cleanBaseline, boolean admitted,
            String reviewedPath) throws Exception {
        Path repository = Files.createTempDirectory(temporary, "repository-");
        git(repository, "init", "-b", "main");
        git(repository, "config", "user.name", "Longo Test");
        git(repository, "config", "user.email", "longo@example.invalid");
        Files.createDirectories(repository.resolve("src"));
        Path file = repository.resolve(reviewedPath);
        Files.writeString(file, headContent);
        git(repository, "--literal-pathspecs", "add", "--", reviewedPath);
        git(repository, "commit", "-m", "baseline");

        String baseline = cleanBaseline ? sha256(headContent) : sha256("preexisting local content\n");
        if (!cleanBaseline) {
            Files.writeString(file, "preexisting local content\n");
        }
        Files.writeString(file, currentContent);
        String current = sha256(currentContent);

        SessionId sessionId = SessionId.of("session-git-delivery");
        RunId runId = RunId.of("run-git-delivery");
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry(reviewedPath, baseline, current, -1, -1, "",
                "", 0, false, CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED,
                "Authoritative patch artifact could not be retained");
        Map<String, Object> verification = Map.of("required", true, "relation", admitted ? "CURRENT" : "STALE", "kind",
                "TEST", "commandDigest", "a".repeat(64), "workspaceDigest", "b".repeat(64), "currentWorkspaceDigest",
                admitted ? "b".repeat(64) : "c".repeat(64), "scopeComplete", admitted, "evidenceComplete", true,
                "admitted", admitted);
        Map<String, Object> data = Map.ofEntries(Map.entry("status", "COMPLETED"),
                Map.entry("reasonCode", "code.completed"), Map.entry("runtimeTermination", "COMPLETED"),
                Map.entry("changeCount", 1), Map.entry("changeEvidenceTruncated", false),
                Map.entry("verification", verification), Map.entry("artifacts", List.of()),
                Map.entry("approvalReceipts", List.of()));
        Path stateDirectory = Files.createTempDirectory(temporary, "state-");
        ProductRunEvidenceStore evidenceStore = new ProductRunEvidenceStore(stateDirectory, repository);
        evidenceStore.write(
                new CodeSessionRunEvidence(sessionId, 2, runId, Instant.now(),
                        CodeSessionRunEvidence.TerminalType.COMPLETED, data, List.of(diff)));
        ProductDeliveryRecoveryStore recoveryStore = new ProductDeliveryRecoveryStore(stateDirectory, repository);
        CodeDeliveryRecoveryState recoveryState = new CodeDeliveryRecoveryState(Map.of(reviewedPath, baseline),
                Map.of(reviewedPath, current), "f".repeat(64));
        recoveryStore.write(sessionId, recoveryState);
        return new Fixture(repository, evidenceStore, recoveryStore, recoveryState, sessionId, runId,
                new ProductGitDeliveryService(repository, evidenceStore, Optional.empty(), AppProtocol.GitDeliveryTargetKind.LOCAL));
    }

    static String git(Path repository, String... arguments) throws Exception {
        String[] command = new String[arguments.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = repository.toString();
        System.arraycopy(arguments, 0, command, 3, arguments.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException(output);
        }
        return output;
    }

    private static String sha256(String value) throws Exception {
        return HexFormat
            .of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    record Fixture(Path repository, ProductRunEvidenceStore evidenceStore,
            ProductDeliveryRecoveryStore recoveryStore, CodeDeliveryRecoveryState recoveryState, SessionId sessionId,
            RunId runId, ProductGitDeliveryService service) {
        AppProtocol.GitDeliveryPreviewParams previewParams() {
            return new AppProtocol.GitDeliveryPreviewParams(sessionId.value(), runId.value());
        }

        AppProtocol.GitPushPreviewParams pushPreviewParams() {
            return new AppProtocol.GitPushPreviewParams(sessionId.value(), runId.value());
        }
    }
}
