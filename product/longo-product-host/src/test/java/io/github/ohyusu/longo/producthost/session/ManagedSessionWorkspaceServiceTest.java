package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.code.workspace.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.ManagedWorkspaceHost;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedWorkspaceRuntime;
import java.time.*;
import java.time.temporal.ChronoUnit;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.producthost.delivery.ProductDeliveryEvidenceSource;
import io.github.ohyusu.longo.producthost.delivery.ProductGitDeliveryService;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ManagedSessionWorkspaceServiceTest {
    @TempDir Path temporary;
    @Test void ignoredDestinationOutputBlocksDeliveryButDoesNotInvalidatePostVerificationGitStatus() throws Exception {
        try (var f = fixture()) {
            Path root = f.plan.sourceRepositoryRoot();
            Files.createDirectories(root.resolve(".git/info"));
            Files.writeString(root.resolve(".git/info/exclude"), "\ntarget/\n", StandardOpenOption.APPEND, StandardOpenOption.CREATE);
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), DestinationCheck.class.getName(), root.toString())
                    .redirectErrorStream(true).start();
            var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), out);
            assertEquals("retained", Files.readString(root.resolve("target/output")));
        }
    }

    /** Keep the worker's process-wide JGit environment out of the host test JVM. */
    public static final class DestinationCheck {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            var inspector = new GitResourceSourceInspector(new GitResourceSourceInspector.ConfigurationSources(List.of(), List.of()));
            var budget = GitResourceWorkerFixture.budget(10_000, 64L << 20);
            assertFalse(inspector.inspectDestination(root, root, budget).dirty());
            Files.writeString(Files.createDirectory(root.resolve("target")).resolve("output"), "retained");
            assertFalse(inspector.inspect(root, root, budget).dirty());
            var failure = assertThrows(java.io.IOException.class, () -> inspector.inspectDestination(root, root, budget));
            assertEquals("session.git-target-unexpected-worktree-entry", failure.getMessage());
        }
    }

    @Test void revokingDeliveryAtTheReviewCheckPreventsSourceCommit() throws Exception {
        try (var f = fixture()) {
            var evidence = ManagedSessionProductHost.reviewEvidence(f.original.store(),
                    f.plan.sourceRepositoryRoot().resolve(f.plan.sourceWorkspaceRelative()));
            var verifier = new io.github.ohyusu.longo.producthost.delivery.ProductTargetVerifier(evidence,
                    (target, artifacts, spec) -> { throw new AssertionError("No target verification"); });
            var allowed = new AtomicBoolean(true);
            var delivery = new ProductManagedDeliveryService(f.original.store(), f.original.access(), owner -> {
                if (!allowed.get()) throw new IllegalStateException("resource revoked");
            }, workerConfiguration(), evidence, verifier).beforeSourceCommit(() -> allowed.set(false));
            var owner = ProductSessionIdentity.alias(f.session());
            var environment = io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment.worktree(f.plan.executionWorkspace(), owner);
            var params = new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(), owner.value(), "review-run",
                    f.plan.sourceBaseCommit(), "2".repeat(40), "3".repeat(64), "reviewed");
            assertEquals("resource revoked", assertThrows(IllegalStateException.class,
                    () -> delivery.commitSource(environment, params, () -> fail("no source commit"))).getMessage());
            assertFalse(allowed.get());
        }
    }

    @Test void reviewUsesOriginalSessionBaseAndNeedsBothCurrentResourceAndSessionRead()throws Exception{
        try(var f=fixture()){
            var permitted=new AtomicBoolean(true);var service=service(f,(s,a)->{if(!permitted.get())throw new IllegalStateException("resource revoked");});
            Files.writeString(f.plan.executionWorkspace().resolve("hello.txt"),"updated\n");
            var review=service.review(f.session()).toCompletableFuture().join();
            assertEquals(f.session().scope(),review.scope());assertEquals(f.session().sessionId(),review.sessionId());
            assertEquals(f.plan.sourceBaseCommit(),review.baseCommit());assertEquals(1,review.files().size());
            assertEquals(CodeDigests.sha256("original\n"),review.files().get(0).baselineDigest());
            assertTrue(review.files().get(0).patch().contains("+updated"));
            assertEquals(AppSessionProtocol.SessionWorkspaceVerificationStatus.UNAVAILABLE,review.verification().status());
            var preview=service.preview(new AppSessionProtocol.SessionDeliveryPreviewParams(f.session().scope(),f.session().sessionId(),review.reviewRef())).toCompletableFuture().join();
            assertEquals(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE,preview.outcome());
            assertEquals(review.reviewRef(),service.review(f.session()).toCompletableFuture().join().reviewRef());
            assertFalse(Files.exists(f.original.data().resolve("run-evidence-v1")));
            assertTrue(Files.isDirectory(f.original.data().resolve("evidence/run-evidence-v1")));
            var reopened=ProductResourceStore.openExisting(f.original.data(),f.plan.sourceRepositoryRoot().resolve(f.plan.sourceWorkspaceRelative()),
                    ProductModelProfile.parse("deepseek","fixture","max",131072, "FIXED"));
            assertEquals(f.original.store().storeId(),reopened.storeId());
            assertTrue(ManagedSessionProductHost.reviewEvidence(reopened,f.plan.sourceRepositoryRoot().resolve(f.plan.sourceWorkspaceRelative()))
                    .managedReview(ProductSessionIdentity.alias(f.session()),review.reviewRef()).isPresent());
            try(var lease=WorkspaceRunLeases.acquireRunLease(f.plan.targetGitDirectory())){
                assertThrows(RuntimeException.class,()->service.review(f.session()).toCompletableFuture().join());
            }
            permitted.set(false);assertThrows(RuntimeException.class,()->service.review(f.session()).toCompletableFuture().join());
            permitted.set(true);f.original.readAllowed().set(false);
            assertThrows(RuntimeException.class,()->service.review(f.session()).toCompletableFuture().join());
        }
    }
    @Test void reviewPermissionDoesNotGrantDeliveryAndForeignSessionCannotReadOriginalReview()throws Exception{
        try(var f=fixture()){
            var service=service(f,(s,a)->{if(a!=ManagedSessionWorkspaceService.Action.REVIEW)throw new IllegalStateException("delivery denied");});
            Files.writeString(f.plan.executionWorkspace().resolve("hello.txt"),"updated\n");
            var review=service.review(f.session()).toCompletableFuture().join();
            var request=new AppSessionProtocol.SessionDeliveryCommitParams(f.session().scope(),f.session().sessionId(),review.reviewRef(),UUID.randomUUID().toString(),
                    f.plan.sourceBaseCommit(),"0".repeat(40),"1".repeat(64),"reviewed");
            assertThrows(RuntimeException.class,()->service.commit(request,false).toCompletableFuture().join());
            assertThrows(RuntimeException.class,()->service.preview(new AppSessionProtocol.SessionDeliveryPreviewParams("foreign",f.session().sessionId(),review.reviewRef())).toCompletableFuture().join());
            assertEquals(f.plan.sourceBaseCommit(),git(f.plan.targetRepositoryRoot(),"rev-parse","HEAD"));
            Files.writeString(f.plan.executionWorkspace().resolve("hello.txt"),"later change\n");
            assertThrows(RuntimeException.class,()->service.preview(new AppSessionProtocol.SessionDeliveryPreviewParams(f.session().scope(),f.session().sessionId(),review.reviewRef())).toCompletableFuture().join());
        }
    }

    @ParameterizedTest @CsvSource({ "true, operation", "false, operation", "false, parent", "false, tree", "false, message" })
    void onlyTheOriginalDeliveryCanAdoptOrAdvanceItsSourceCommit(boolean observe, String changed) throws Exception {
        try (var f = fixture()) {
            var qualified = qualifiedCommands(f, 1).get(0);
            var access = turnObservations(f, ref -> terminal(qualified, TurnView.Termination.Reason.COMPLETED));
            var service = service(f, access, (s, a) -> {});
            var review = service.review(f.session()).toCompletableFuture().join();
            var file = review.files().get(0);
            var entry = new CodeWorkspaceDiffEntry(file.path(), file.baselineDigest(), file.currentDigest(),
                    -1, -1, "", "", 0, false, CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE, "Original review");
            var facts = new ProductDeliveryEvidenceSource.Evidence(List.of(entry), Optional.empty(),
                    review.verification().kind(), review.verification().commandDigest(), review.workspaceDigest());
            var source = new ProductGitDeliveryService(f.plan.executionWorkspace(), (owner, run) -> Optional.of(facts),
                    Optional.empty(), AppProtocol.GitDeliveryTargetKind.MANAGED);
            var owner = ProductSessionIdentity.alias(f.session()).value();
            var run = review.reviewRef().substring(7);
            Path repository = f.plan.targetRepositoryRoot();
            git(repository, "config", "user.name", "Reviewed Change");
            git(repository, "config", "user.email", "review@example.invalid");
            var preview = source.preview(new AppProtocol.GitDeliveryPreviewParams(owner, run));
            assertEquals(AppProtocol.GitDeliveryPreviewOutcome.READY, preview.outcome(), preview.toString());
            var params = new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(), owner, run,
                    preview.headOid(), preview.treeOid(), preview.previewDigest(), "Ship reviewed change");
            // Stop after the real reviewed source ref update and before opening the managed target handoff.
            var receipt = source.commit(params).receipt().get(0);
            git(repository, "commit", "--allow-empty", "-m", "later change");
            var head = git(repository, "rev-parse", "HEAD");
            var exact = new AppSessionProtocol.SessionDeliveryCommitParams(f.session().scope(), f.session().sessionId(),
                    review.reviewRef(), params.operationId(), params.expectedHeadOid(), params.expectedTreeOid(), params.previewDigest(), params.message());
            var reopened = service(f, access, (s, a) -> {});
            var recovered = reopened.commit(exact, true).toCompletableFuture().join();
            assertEquals(receipt.commitOid(), recovered.receipt().get(0).commitOid());
            assertEquals(receipt.operationId(), recovered.receipt().get(0).operationId());
            assertEquals(head, recovered.currentHeadOid());

            var other = new AppSessionProtocol.SessionDeliveryCommitParams(exact.scope(), exact.sessionId(), exact.reviewRef(),
                    changed.equals("operation") ? UUID.randomUUID().toString() : exact.operationId(),
                    changed.equals("parent") ? head : exact.expectedHeadOid(),
                    changed.equals("tree") ? "0".repeat(40) : exact.expectedTreeOid(),
                    exact.previewDigest(), changed.equals("message") ? "Different message" : exact.message());
            var evidence = ManagedSessionProductHost.reviewEvidence(f.original.store(), f.plan.sourceRepositoryRoot().resolve(f.plan.sourceWorkspaceRelative()));
            var verifierIntent = evidence.deliveryOperationDirectory(ProductSessionIdentity.alias(f.session()),
                    RunId.of(run), other.operationId()).resolve("verification-intent.json");
            AppSessionProtocol.SessionDeliveryCommitResult response;
            try {
                response = reopened.commit(other, observe).toCompletableFuture().join();
            } finally {
                assertFalse(Files.exists(verifierIntent), "Conflicting request opened a new target verification intent");
            }
            assertEquals(AppProtocol.GitDeliveryCommitOutcome.STALE, response.outcome());
            assertEquals(other.operationId(), response.operationId());
            assertEquals("git.original-delivery-conflict", response.reasonCode());
            assertTrue(response.receipt().isEmpty());
            assertFalse(response.deliveryComplete());
            assertEquals(head, git(repository, "rev-parse", "HEAD"));
            assertEquals(receipt.parentOid(), git(f.plan.sourceRepositoryRoot(), "rev-parse", "HEAD"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = { false, true })
    void completedVerificationRemainsEligibleInEitherCandidateOrder(boolean completedFirst) throws Exception {
        try (var f = fixture()) {
            var commands = qualifiedCommands(f, 2);
            var first = commands.get(0); var second = commands.get(1);
            var expected = completedFirst ? first : second;
            var observed = new ArrayList<TurnRef>();
            var access = turnObservations(f, ref -> {
                observed.add(ref);
                return terminal(ref.equals(first.prepared().source().turnRef()) ? first : second,
                        ref.equals(expected.prepared().source().turnRef())
                                ? TurnView.Termination.Reason.COMPLETED : TurnView.Termination.Reason.FAILED);
            });
            var review = service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join();
            assertEquals(AppSessionProtocol.SessionWorkspaceVerificationStatus.VERIFIED, review.verification().status());
            assertEquals(expected.prepared().source().turnRef().turnId(), review.verification().turnId());
            assertEquals(expected.operation().runId(), review.verification().executionId());
            assertEquals(expected.spec().originalCommandDigest(), review.verification().commandDigest());
            assertEquals(completedFirst ? List.of(first.prepared().source().turnRef())
                    : List.of(first.prepared().source().turnRef(), second.prepared().source().turnRef()), observed);
        }
    }

    @ParameterizedTest @ValueSource(booleans = { false, true })
    void lastSettledSameTreeVerificationDecidesEligibility(boolean failedLast) throws Exception {
        try (var f = fixture()) {
            var commands = commands(f, 2, "hello.txt", failedLast ? 1 : 0);
            for (var command : commands) {
                int ordinal = ManagedWorkspaceCommandEvidence.ordinal(
                        command.operation().artifactDirectory().resolve("original-command-material.json"));
                assertEquals("verified-turn-" + (ordinal - 1), command.prepared().source().turnRef().turnId());
            }
            var access = turnObservations(f, ref -> terminal(commands.stream()
                    .filter(c -> c.prepared().source().turnRef().equals(ref)).findFirst().orElseThrow(),
                    TurnView.Termination.Reason.COMPLETED));
            var review = service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join();
            assertEquals(failedLast ? AppSessionProtocol.SessionWorkspaceVerificationStatus.UNAVAILABLE
                    : AppSessionProtocol.SessionWorkspaceVerificationStatus.VERIFIED, review.verification().status());
            if (!failedLast) assertEquals("verified-turn-1", review.verification().turnId());
        }
    }

    @ParameterizedTest @CsvSource({"GIT_DIFF_CHECK, false", "MAVEN_COMPILE, false", "MAVEN, true", "JAVA_COMPILE, true"})
    void javaReviewRequiresApplicableVerification(String kind, boolean accepted) throws Exception {
        try (var f = fixture()) {
            var command = commands(f, 0, 1, "Example.java", -1, kind).get(0);
            var access = turnObservations(f, ref -> {
                assertTrue(accepted, "Weak verification must be rejected before querying the turn");
                return terminal(command, TurnView.Termination.Reason.COMPLETED);
            });
            var review = service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join();
            assertEquals(accepted ? AppSessionProtocol.SessionWorkspaceVerificationStatus.VERIFIED
                    : AppSessionProtocol.SessionWorkspaceVerificationStatus.UNAVAILABLE, review.verification().status());
        }
    }

    @ParameterizedTest @ValueSource(booleans = { false, true })
    void retainedGitScopeRequiresTheOriginalRepository(boolean nested) throws Exception {
        try (var f = fixture()) {
            Path child = Files.createDirectory(f.plan.executionWorkspace().resolve("child"));
            // Exclude the independent checkout from the parent Git change list.
            Path info = Files.createDirectories(f.plan.targetGitDirectory().resolve("info"));
            Files.writeString(info.resolve("exclude"), "\nchild/\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (nested) git(child, "init", "-q");
            var command = commands(f, 0, 1, "hello.txt", -1, "GIT_DIFF_CHECK", "child").get(0);
            var access = turnObservations(f, ref -> terminal(command, TurnView.Termination.Reason.COMPLETED));
            var review = service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join();
            assertEquals(nested ? AppSessionProtocol.SessionWorkspaceVerificationStatus.UNAVAILABLE
                    : AppSessionProtocol.SessionWorkspaceVerificationStatus.VERIFIED, review.verification().status());
        }
    }

    @Test void lateFailureInvalidatesAnAlreadyPublishedReviewOnPreview() throws Exception {
        try (var f = fixture()) {
            var first = qualifiedCommands(f, 1).get(0);
            var service = service(f, turnObservations(f, ref -> terminal(first,
                    TurnView.Termination.Reason.COMPLETED)), (s, a) -> {});
            var review = service.review(f.session()).toCompletableFuture().join();
            assertEquals(AppSessionProtocol.SessionWorkspaceVerificationStatus.VERIFIED, review.verification().status());
            commands(f, 1, 1, "hello.txt", 1, "GIT_DIFF_CHECK");
            var params = new AppSessionProtocol.SessionDeliveryPreviewParams(f.session().scope(),
                    f.session().sessionId(), review.reviewRef());
            var failure = assertThrows(RuntimeException.class, () -> service.preview(params).toCompletableFuture().join());
            assertEquals("workspace.review-verification-changed", rootCause(failure).getMessage());
        }
    }

    @Test void aPendingCommandKeepsItsOriginalOrdinalAcrossAnotherPublication() throws Exception {
        try (var f = fixture()) {
            var first = qualifiedCommands(f, 1).get(0);
            var path = first.operation().artifactDirectory().resolve("original-command-material.json");
            Files.move(path, path.resolveSibling(path.getFileName() + ".preparing"));
            var other = commands(f, 1, 1, "hello.txt", 1, "GIT_DIFF_CHECK").get(0);
            assertEquals(2, ManagedWorkspaceCommandEvidence.ordinal(
                    other.operation().artifactDirectory().resolve("original-command-material.json")));
            ManagedWorkspaceCommandEvidence.retain(first.operation(), first.prepared(), first.spec());
            assertEquals(1, ManagedWorkspaceCommandEvidence.ordinal(path));
        }
    }

    @Test void soleCompletedVerificationHasExactWorkspaceCommandAndRunBinding() throws Exception {
        try (var f = fixture()) {
            var command = qualifiedCommands(f, 1).get(0);
            var review = service(f, turnObservations(f, ref -> terminal(command, TurnView.Termination.Reason.COMPLETED)),
                    (s, a) -> {}).review(f.session()).toCompletableFuture().join();
            assertEquals(AppSessionProtocol.SessionWorkspaceVerificationStatus.VERIFIED, review.verification().status());
            assertEquals(command.prepared().source().turnRef().turnId(), review.verification().turnId());
            assertEquals(command.operation().runId(), review.verification().executionId());
            assertEquals(command.prepared().digest(), review.verification().preparedCallRef());
        }
    }


    @ParameterizedTest @ValueSource(strings = { "FAILED", "CANCELLED", "DEADLINE_EXCEEDED", "RUNNING" })
    void locallyQualifiedCommandsWithoutCompletedTurnRemainUnavailable(String state) throws Exception {
        try (var f = fixture()) {
            var commands = qualifiedCommands(f, 2);
            var access = turnObservations(f, ref -> {
                var command = commands.stream().filter(c -> c.prepared().source().turnRef().equals(ref)).findFirst().orElseThrow();
                return observation(command, state, command.operation().runId());
            });
            var review = service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join();
            assertEquals(AppSessionProtocol.SessionWorkspaceVerificationStatus.UNAVAILABLE, review.verification().status());
        }
    }

    @Test void unavailableTurnObservationCannotBeHiddenByAnotherCompletedCandidate() throws Exception {
        try (var f = fixture()) {
            var commands = qualifiedCommands(f, 2); var observed = new ArrayList<TurnRef>();
            var access = turnObservations(f, ref -> {
                observed.add(ref);
                if (ref.equals(commands.get(0).prepared().source().turnRef())) throw new IllegalStateException("original-turn-read-unavailable");
                return terminal(commands.get(1), TurnView.Termination.Reason.COMPLETED);
            });
            var failure = assertThrows(RuntimeException.class, () -> service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join());
            assertEquals("original-turn-read-unavailable", rootCause(failure).getMessage());
            assertEquals(List.of(commands.get(0).prepared().source().turnRef()), observed);
        }
    }

    @Test void originalTurnRunMismatchCannotBeHiddenByAnotherCompletedCandidate() throws Exception {
        try (var f = fixture()) {
            var commands = qualifiedCommands(f, 2); var observed = new ArrayList<TurnRef>();
            var access = turnObservations(f, ref -> {
                observed.add(ref);
                return observation(commands.get(0), "COMPLETED", commands.get(1).operation().runId());
            });
            var failure = assertThrows(RuntimeException.class, () -> service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join());
            assertEquals("workspace.review-original-turn-mismatch", rootCause(failure).getMessage());
            assertEquals(List.of(commands.get(0).prepared().source().turnRef()), observed);
        }
    }

    @Test void selectedOriginalMaterialMustStillMatchItsFrozenCandidate() throws Exception {
        try (var f = fixture()) {
            var command = qualifiedCommands(f, 1).get(0);
            var access = turnObservations(f, ref -> {
                try { Files.writeString(command.operation().artifactDirectory().resolve("original-command-material.json"), "\n", StandardOpenOption.APPEND); }
                catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                return terminal(command, TurnView.Termination.Reason.COMPLETED);
            });
            var failure = assertThrows(RuntimeException.class, () -> service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join());
            assertEquals("workspace.review-command-material-changed", rootCause(failure).getMessage());
        }
    }

    @Test void selectedVerificationCannotBeSavedForAChangedCurrentTree() throws Exception {
        try (var f = fixture()) {
            var command = qualifiedCommands(f, 1).get(0);
            var access = turnObservations(f, ref -> {
                try { Files.writeString(f.plan.executionWorkspace().resolve("hello.txt"), "changed during authority read\n"); }
                catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                return terminal(command, TurnView.Termination.Reason.COMPLETED);
            });
            var failure = assertThrows(RuntimeException.class, () -> service(f, access, (s, a) -> {}).review(f.session()).toCompletableFuture().join());
            assertEquals("workspace.review-tree-changed", rootCause(failure).getMessage());
        }
    }

    @ParameterizedTest @ValueSource(booleans = { false, true })
    void currentSessionAndResourcePermissionAreRecheckedAfterTurnProof(boolean revokeSession) throws Exception {
        try (var f = fixture()) {
            var command = qualifiedCommands(f, 1).get(0); var permitted = new AtomicBoolean(true);
            var access = turnObservations(f, ref -> {
                if (revokeSession) f.original.readAllowed().set(false); else permitted.set(false);
                return terminal(command, TurnView.Termination.Reason.COMPLETED);
            });
            var failure = assertThrows(RuntimeException.class, () -> service(f, access, (s, a) -> {
                if (!permitted.get()) throw new IllegalStateException("resource revoked");
            }).review(f.session()).toCompletableFuture().join());
            if (!revokeSession) assertEquals("resource revoked", rootCause(failure).getMessage());
            else assertInstanceOf(ReadFailure.class, rootCause(failure));
        }
    }

    private static Throwable rootCause(Throwable failure) {
        while (failure.getCause() != null) failure = failure.getCause();
        return failure;
    }


    @Test void previewDoesNotObserveSessionAuthorityWhileHoldingWorkspace() throws Exception {
        try (var f = fixture()) {
            var command = qualifiedCommands(f, 1).get(0);
            var delegate = turnObservations(f, ref -> terminal(command, TurnView.Termination.Reason.COMPLETED));
            var underWorkspace = new ArrayList<String>();
            var access = (SessionAccess) java.lang.reflect.Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                    new Class<?>[] { SessionAccess.class }, (proxy, method, args) -> {
                        if (method.getName().equals("creationCommand")) {
                            try (var held = WorkspaceRunLeases.acquireRunLease(f.plan.targetGitDirectory())) { assertNotNull(held); }
                            catch (IllegalStateException unavailable) {
                                underWorkspace.add(Arrays.stream(Thread.currentThread().getStackTrace())
                                        .filter(frame -> frame.getClassName().startsWith("io.github.ohyusu.longo.producthost."))
                                        .map(frame -> frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber())
                                        .limit(9).collect(java.util.stream.Collectors.joining(" <- ")));
                            }
                        }
                        return invoke(method, delegate, args);
                    });
            var service = service(f, access, (s, a) -> {});
            var review = service.review(f.session()).toCompletableFuture().join();
            assertEquals(AppSessionProtocol.SessionWorkspaceVerificationStatus.VERIFIED, review.verification().status());
            service.preview(new AppSessionProtocol.SessionDeliveryPreviewParams(f.session().scope(),
                    f.session().sessionId(), review.reviewRef())).toCompletableFuture().join();
            assertTrue(underWorkspace.isEmpty(), underWorkspace.toString());
        }
    }


    @Test void preparedPreviewObservesReceiptsLocallyAndCannotBeReusedForWrites() throws Exception {
        try (var f = fixture()) {
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            var access = (SessionAccess) java.lang.reflect.Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                    new Class<?>[] { SessionAccess.class }, (proxy, method, args) -> {
                        if (method.getName().equals("creationCommand")) {
                            try (var held = WorkspaceRunLeases.acquireRunLease(f.plan.targetGitDirectory())) { assertNotNull(held); }
                            reads.incrementAndGet();
                        }
                        return invoke(method, f.original.access(), args);
                    });
            var allowed = new AtomicBoolean(true);
            var evidence = ManagedSessionProductHost.reviewEvidence(f.original.store(), f.plan.sourceRepositoryRoot().resolve(f.plan.sourceWorkspaceRelative()));
            var verifier = new io.github.ohyusu.longo.producthost.delivery.ProductTargetVerifier(evidence,
                    (target, artifacts, spec) -> { throw new AssertionError("Preview must not dispatch a target verifier"); });
            var delivery = new ProductManagedDeliveryService(f.original.store(), access, owner -> {
                if (!allowed.get()) throw new IllegalStateException("resource revoked");
            }, workerConfiguration(), evidence, verifier);
            var owner = ProductSessionIdentity.alias(f.session());
            var environment = io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment.worktree(f.plan.executionWorkspace(), owner);
            delivery.preparePreview(environment);
            assertThrows(IllegalStateException.class, () -> delivery.preparePreview(environment));
            var receipt = new AppProtocol.GitCommitReceipt(UUID.randomUUID().toString(), owner.value(), "review-run",
                    "1".repeat(40), f.plan.sourceBaseCommit(), "2".repeat(40), "main", "reviewed", Instant.now().toString());
            var params = new AppProtocol.GitDeliveryCommitParams(receipt.operationId(), owner.value(), receipt.runId(),
                    receipt.parentOid(), receipt.treeOid(), "3".repeat(64), receipt.message());
            var committed = new WorkspaceResourceCreation(access).recover(f.original.store(), owner).toCompletableFuture().join();
            int authenticated = reads.get();
            Path metadata = committed.originalPackage().resolve("metadata.json"); byte[] retained = Files.readAllBytes(metadata);
            try (var held = f.original.store().acquireReviewedDeliveryCommit(committed)) {
                assertFalse(delivery.observe(environment, receipt).complete()); // Existing-receipt preview branch.
                assertEquals(authenticated, reads.get());
                var wrong = io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment.worktree(f.plan.sourceRepositoryRoot(), owner);
                assertThrows(IllegalStateException.class, () -> delivery.observe(wrong, receipt));
                assertThrows(IllegalStateException.class, () -> delivery.commitSource(environment, params, () -> fail("no source commit")));
                assertThrows(IllegalStateException.class, () -> delivery.apply(environment, params, receipt));
                assertThrows(IllegalStateException.class, () -> delivery.reconcile(environment, receipt));
                allowed.set(false);
                assertThrows(IllegalStateException.class, () -> delivery.observe(environment, receipt));
                allowed.set(true);
                var changed = WorkspaceResourceDocuments.read(retained, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
                ((tools.jackson.databind.node.ObjectNode) changed.get("resourceRelation")).put("workspacePreparation", "FAILED");
                Files.write(metadata, WorkspaceResourceDocuments.encode(changed, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
                assertEquals("session.workspace-not-ready", assertThrows(IllegalStateException.class,
                        () -> delivery.observe(environment, receipt)).getMessage());
                Files.write(metadata, retained);
                changed = WorkspaceResourceDocuments.read(retained, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
                ((tools.jackson.databind.node.ObjectNode) changed.get("resourceRelation")).put("planDigest", "0".repeat(64));
                Files.write(metadata, WorkspaceResourceDocuments.encode(changed, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
                assertThrows(RuntimeException.class, () -> delivery.observe(environment, receipt));
                assertEquals(authenticated, reads.get());
            } finally { Files.write(metadata, retained); }
        }
    }

    @Test void eachPreviewRequestStillRequiresCurrentSessionReadPermission() throws Exception {
        try (var f = fixture()) {
            var command = qualifiedCommands(f, 1).get(0);
            var access = turnObservations(f, ref -> terminal(command, TurnView.Termination.Reason.COMPLETED));
            var service = service(f, access, (s, a) -> {});
            var review = service.review(f.session()).toCompletableFuture().join();
            var request = new AppSessionProtocol.SessionDeliveryPreviewParams(f.session().scope(), f.session().sessionId(), review.reviewRef());
            service.preview(request).toCompletableFuture().join();
            f.original.readAllowed().set(false);
            var denied = assertThrows(RuntimeException.class, () -> service.preview(request).toCompletableFuture().join());
            assertInstanceOf(ReadFailure.class, rootCause(denied));
        }
    }

    private static ProductManagedDeliveryService.WorkerConfiguration workerConfiguration() {
        return new ProductManagedDeliveryService.WorkerConfiguration(Path.of(System.getProperty("java.home")),
                List.of(Path.of(System.getProperty("java.class.path").split(java.io.File.pathSeparator)[0])),
                Path.of(System.getProperty("user.home")));
    }

    private List<ManagedWorkspaceCommandEvidence.Original> qualifiedCommands(Fixture f, int count) throws Exception {
        return commands(f, count, "hello.txt", -1);
    }

    private List<ManagedWorkspaceCommandEvidence.Original> commands(Fixture f, int count, String changedPath, int failedIndex) throws Exception {
        return commands(f, 0, count, changedPath, failedIndex, "GIT_DIFF_CHECK");
    }

    private List<ManagedWorkspaceCommandEvidence.Original> commands(Fixture f, int from, int count,
            String changedPath, int failedIndex, String kind) throws Exception {
        return commands(f, from, count, changedPath, failedIndex, kind, ".");
    }
    private List<ManagedWorkspaceCommandEvidence.Original> commands(Fixture f, int from, int count,
            String changedPath, int failedIndex, String kind, String cwd) throws Exception {
        Files.writeString(f.plan.executionWorkspace().resolve(changedPath), "updated\n");
        String domain = "sha256:" + "d".repeat(64);
        var resources = new WorkspaceExecutionResources(f.original.store(), f.original.access(), domain, (s, a) -> {});
        var binding = resources.resolveRetained(f.session()).toCompletableFuture().join();
        var materials = new HashMap<String, byte[]>();
        var adapter = new ManagedWorkspaceCommandAdapter(resources, "workspace", "run_command",
                new ManagedWorkspaceFileAdapter.Materials() {
                    public void retain(String digest, byte[] bytes) { materials.putIfAbsent(digest, bytes.clone()); }
                    public byte[] read(String digest) { return materials.get(digest).clone(); }
                }, target -> new ManagedWorkspaceCommandConfiguration(CommandRunner.unconfinedHost(),
                        f.original.data().resolve("command-home"), f.original.data().resolve("command-tmp"),
                        true, "none", Duration.ofSeconds(10), Map.of()),
                Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE);
        var commands = new ArrayList<ManagedWorkspaceCommandEvidence.Original>();
        var argv = switch (kind) {
            case "MAVEN_COMPILE" -> List.of("mvn", "compile");
            case "MAVEN" -> List.of("mvn", "test");
            case "JAVA_COMPILE" -> List.of("javac", changedPath);
            case "GIT_DIFF_CHECK" -> List.of("git", "diff", "--check");
            default -> throw new IllegalArgumentException(kind);
        };
        for (int i = from; i < from + count; i++) {
            boolean failed = i == failedIndex;
            String input = new String(WorkspaceResourceDocuments.encode(Map.of("argv", argv, "timeoutSeconds", 5, "cwd", cwd), 4096),
                    StandardCharsets.UTF_8);
            byte[] inputBytes = input.getBytes(StandardCharsets.UTF_8);
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            String run = UUID.nameUUIDFromBytes(("review-run-" + i).getBytes(StandardCharsets.UTF_8)).toString();
            var source = new PreparedOperationSource(TurnRef.of(f.session(), "verified-turn-" + i),
                    CommandRef.of(f.session().scope(), "verified-submit-" + i),
                    new OccurrenceRef(new RunRef("native-domain", run), "preparation-" + i),
                    digest('1'), digest('2'), digest('3'), digest('4'), "call-" + i, "run_command",
                    new SchemaContent(PostgresManagedWorkspaceRuntime.TOOL_INPUT_SCHEMA, 1, "tool-input",
                            new Blob("sha256:" + WorkspaceResourceDocuments.digest(inputBytes), inputBytes.length, "application/json")),
                    "workspace", digest('5'), now, now.plusSeconds(600), 0);
            var target = adapter.prepareTarget(source, "workspace");
            var prepared = adapter.prepare(new ManagedWorkspaceHost.Preparation(source, target,
                    ToolCall.of(ToolCallId.of("call-" + i), "run_command", ToolInput.json(input), Map.of())));
            var spec = adapter.retained(prepared);
            var operation = resources.operation(binding, "native-domain", run, "command-" + i, prepared.digest());
            var command = new ManagedWorkspaceCommandEvidence.Original(operation, prepared, spec);
            resources.withPreparedObservation(binding, WorkspaceExecutionResources.Access.READ, paths -> {
                // Model settled command facts through the real canonical checkpoint writer; never dispatch a process.
                ManagedWorkspaceCommandEvidence.retain(operation, prepared, spec);
                var tree = WorkspaceEvidence.captureTree(paths, resources.artifactRoot(binding), FaultInjector.NONE);
                assertTrue(tree.complete());
                assertEquals("sha256:" + tree.digest(), prepared.expectedWorkspaceDigest());
                var retained = WorkspaceEvidenceCheckpoint.openPreparedWriter(paths, operation.artifactDirectory(), FaultInjector.NONE);
                var identity = new CommandSettlement.PreparedIdentity(operation.occurrenceDigest().substring(7),
                        prepared.digest(), spec.originalCommandDigest());
                retained.beginPreparedCommand(identity);
                String json = new String(WorkspaceResourceDocuments.encode(Map.of(
                        "commandDigest", spec.originalCommandDigest(),
                        "verification", Map.of("accepted", !failed, "kind", kind, "scopePaths",
                                List.of(kind.startsWith("MAVEN") ? "." : changedPath)),
                        "settlement", Map.of("workspaceBeforeDigest", tree.digest(), "workspaceAfterDigest", tree.digest(), "complete", true)), 4096), StandardCharsets.UTF_8);
                var observation = new CommandSettlement.PreparedObservation(identity.occurrenceDigest(),
                        identity.preparedCallRef(), identity.commandDigest(), "FINISHED",
                        Optional.of(failed ? ToolResult.failure("code.command-failed", "Exit code 1")
                                : ToolResult.successJson(json)), true);
                retained.finishPreparedCommand(observation, Map.of());
                assertEquals(observation, CommandTool.observePrepared(paths, operation.artifactDirectory(),
                        identity.occurrenceDigest(), identity.preparedCallRef(), identity.commandDigest()));
                assertEquals(command, ManagedWorkspaceCommandEvidence.read(
                        operation.artifactDirectory().resolve("original-command-material.json"), resources, binding));
                return null;
            }).toCompletableFuture().join();
            commands.add(command);
        }
        commands.sort(Comparator.comparing(c -> c.operation().artifactDirectory().toString()));
        return commands;
    }

    private static TurnResponse terminal(ManagedWorkspaceCommandEvidence.Original command, TurnView.Termination.Reason reason) {
        return observation(command, reason.name(), command.operation().runId());
    }

    private static TurnResponse observation(ManagedWorkspaceCommandEvidence.Original command, String state, String runId) {
        var source = command.prepared().source(); Instant at = source.preparedAt();
        var turn = TurnView.of(source.turnRef(), source.submitCommandRef(), 2, at,
                TurnView.Binding.bound(at, 0, TurnView.ExecutionRef.durable(runId)),
                state.equals("RUNNING") ? TurnView.Progress.running() : TurnView.Progress.terminal(
                        TurnView.Termination.of(TurnView.Termination.Reason.valueOf(state), at.plusSeconds(1), Optional.empty(), Optional.empty())),
                TurnView.OutputCollection.of(0, "original-outputs"),
                TurnView.EffectCollection.of(TurnView.EffectCollection.Coverage.COMPLETE, 1, 0, 0, 0, "original-effects"),
                TurnView.Verification.notRequested(), TurnView.Delivery.notRequested());
        return TurnResponse.of(ReadCut.of(source.turnRef().sessionRef().scope(), 2, "original-cut", at.plusSeconds(1)), turn);
    }

    private static SessionAccess turnObservations(Fixture f, java.util.function.Function<TurnRef, TurnResponse> observations) {
        return (SessionAccess) java.lang.reflect.Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                new Class<?>[] { SessionAccess.class }, (proxy, method, args) -> {
                    if (!method.getName().equals("session")) return invoke(method, f.original.access(), args);
                    var handle = f.original.access().session((SessionRef) args[0]);
                    return java.lang.reflect.Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                            new Class<?>[] { SessionHandle.class }, (borrowed, operation, input) -> {
                                if (!operation.getName().equals("turn")) return invoke(operation, handle, input);
                                for (Path path : List.of(f.plan.targetRepositoryRoot(), f.plan.targetGitDirectory(), f.plan.executionWorkspace()))
                                    try (var held = WorkspaceRunLeases.acquireRunLease(path)) { assertNotNull(held); }
                                handle.snapshot().toCompletableFuture().join(); // Preserve real current Session read permission.
                                var ref = (TurnRef) input[0]; assertEquals(handle.ref(), ref.sessionRef());
                                return java.util.concurrent.CompletableFuture.completedFuture(observations.apply(ref));
                            });
                });
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
    }

    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }

    private ManagedSessionWorkspaceService service(Fixture f,ManagedSessionWorkspaceService.CurrentAccess permission)throws Exception{
        return service(f, f.original.access(), permission);
    }
    private ManagedSessionWorkspaceService service(Fixture f,SessionAccess access,ManagedSessionWorkspaceService.CurrentAccess permission)throws Exception{
        return new ManagedSessionWorkspaceService(f.original.store(),access,"sha256:"+"d".repeat(64),f.plan.sourceRepositoryRoot().resolve(f.plan.sourceWorkspaceRelative()),permission,
                workerConfiguration(),
                ManagedSessionProductHost.reviewEvidence(f.original.store(),f.plan.sourceRepositoryRoot().resolve(f.plan.sourceWorkspaceRelative())),
                (target,artifacts,spec)->{throw new AssertionError("Review must not open a command mechanism");});
    }
    private Fixture fixture()throws Exception{
        var factory=new WorkspaceResourceAdmissionTest();factory.temporary=temporary;var original=factory.fixture();
        try{
            var old=original.plan();git(old.sourceRepositoryRoot(),"init","-b","main");
            Files.writeString(old.sourceRepositoryRoot().resolve("workspace/hello.txt"),"original\n");git(old.sourceRepositoryRoot(),"add",".");
            git(old.sourceRepositoryRoot(),"-c","user.name=Review Test","-c","user.email=review@example.invalid","commit","-m","base");
            String commit=git(old.sourceRepositoryRoot(),"rev-parse","HEAD");var alias=ProductSessionIdentity.alias(original.created().result().sessionRef());String key=SessionStorageKey.of(alias);
            Path target=old.targetRepositoryRoot().resolveSibling(key);
            var plan=new WorkspaceResourcePlan(old.storeId(),old.layoutVersion(),alias,key,old.resourceOperationId(),old.sourceRepositoryRoot(),old.sourceGitCommonDirectory(),
                    old.sourceWorkspaceRelative(),Optional.of("main"),commit,false,old.sourceCapabilityDigest(),old.checkoutPolicySnapshot(),target,target.resolve(".git"),target.resolve("workspace"),
                    old.taskRef(),old.materializationBudget(),old.createdAt());
            var committed=original.admission((s,p)->{},p->{}).prepare(original.created().lookupRef(),original.created().result().sessionRef(),plan,"");
            git(old.sourceRepositoryRoot(),"clone","--no-hardlinks",old.sourceRepositoryRoot().toString(),target.toString());
            Path metadata=committed.originalPackage().resolve("metadata.json");var doc=WorkspaceResourceDocuments.read(Files.readAllBytes(metadata),WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            ((tools.jackson.databind.node.ObjectNode)doc.get("resourceRelation")).put("workspacePreparation","READY");Files.write(metadata,WorkspaceResourceDocuments.encode(doc,WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
            return new Fixture(original,plan);
        }catch(Throwable failure){original.close();throw failure;}
    }
    private record Fixture(WorkspaceResourceAdmissionTest.Fixture original,WorkspaceResourcePlan plan)implements AutoCloseable{
        SessionRef session(){return original.created().result().sessionRef();}public void close(){original.close();}
    }
    private static String git(Path root,String...args)throws Exception{
        var command=new ArrayList<String>(List.of("git","-C",root.toString()));command.addAll(List.of(args));var builder=new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("GIT_CONFIG_NOSYSTEM","1");builder.environment().put("GIT_CONFIG_GLOBAL","/dev/null");var process=builder.start();
        String out=new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);assertEquals(0,process.waitFor(),out);return out.strip();
    }
}
