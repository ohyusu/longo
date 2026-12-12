package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.producthost.delivery.ProductTargetVerifier;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Original delivery's retained W spans fixed Git execution, independent settlement and target verification. */
final class WorkspaceDeliveryExecution {
    record Result(Optional<WorkspaceResourceAttempt.ObservedResult> handoff,
            Optional<AppProtocol.GitTargetVerification> verification, boolean settled, boolean retained,
            Optional<Throwable> diagnostic) {}
    private final ProductResourceStore store;
    private final WorkspaceResourceExecution.FixedWorker worker;
    private final Runnable requireCurrentDeliveryAccess;

    WorkspaceDeliveryExecution(ProductResourceStore store, WorkspaceResourceExecution.FixedWorker worker,
            Runnable requireCurrentDeliveryAccess) {
        this.store = Objects.requireNonNull(store); this.worker = Objects.requireNonNull(worker);
        this.requireCurrentDeliveryAccess = Objects.requireNonNull(requireCurrentDeliveryAccess);
    }

    Result advance(WorkspaceResourcePreparation.CommittedResourcePlan committed, WorkspaceResourceDeliveryAuthority authority,
            AppProtocol.GitCommitReceipt receipt, ProductTargetVerifier.Prepared verifier) {
        Objects.requireNonNull(verifier);
        return advance(committed, authority, receipt, verifier::reviewedWorkspaceMatches, verifier::prepareMechanism, verifier::executeOnce);
    }

    // The package seam permits deterministic settlement-window tests; production passes only the prepared original verifier.
    Result advance(WorkspaceResourcePreparation.CommittedResourcePlan committed, WorkspaceResourceDeliveryAuthority authority,
            AppProtocol.GitCommitReceipt receipt, Function<AppProtocol.GitCommitReceipt, AppProtocol.GitTargetVerification> verifier) {
        return advance(committed,authority,receipt,()->true,()->{},verifier);
    }

    private Result advance(WorkspaceResourcePreparation.CommittedResourcePlan committed,WorkspaceResourceDeliveryAuthority authority,
            AppProtocol.GitCommitReceipt receipt,BooleanSupplier reviewedWorkspaceMatches,Runnable prepareMechanism,
            Function<AppProtocol.GitCommitReceipt,AppProtocol.GitTargetVerification> verifier) {
        Objects.requireNonNull(verifier); authority.validateAgainst(committed.plan()); requireReceipt(authority, receipt);
        requireCurrentDeliveryAccess.run();
        Path operation = operation(committed, authority);
        Optional<WorkspaceResourceAttempt.ObservedResult> handoff = Optional.empty();
        Optional<AppProtocol.GitTargetVerification> verification = Optional.of(AppProtocol.GitTargetVerification.notStarted());
        boolean settledKnown = false, retained = true;
        Throwable diagnostic = null;
        try {
            Optional<WorkspaceResourceGroup.State> prior = Files.exists(operation.resolve("group.json"), LinkOption.NOFOLLOW_LINKS)
                    ? Optional.of(requireOriginalGroup(committed, authority, WorkspaceResourceGroup.read(operation.resolve("group.json")))) : Optional.empty();
            try (var nativeGroup = store.acquireDeliveryGroup(committed, authority, prior.map(WorkspaceResourceGroup.State::identity))) {
                WorkspaceResourceGroup.State group = store.withResourceControl(committed, () -> {
                    requireCurrentDeliveryAccess.run(); makeOperationDirectories(operation);
                    if (Files.exists(operation.resolve("group.json"), LinkOption.NOFOLLOW_LINKS)) {
                        var existing = requireOriginalGroup(committed, authority, WorkspaceResourceGroup.read(operation.resolve("group.json")));
                        if (prior.isEmpty() || !prior.orElseThrow().equals(existing)) throw invalid();
                        return existing;
                    }
                    if (prior.isPresent()) throw invalid();
                    var plan = committed.plan();
                    var identity = new WorkspaceResourceGroup.Identity(store.resourceDataDirectory(), plan.storeId(), plan.ownerSessionId(),
                            plan.ownerKey(), plan.resourceOperationId(), committed.digest(), UUID.randomUUID(), UUID.randomUUID(),
                            WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF, authority.requiredWorkspaces(), Optional.of(authority));
                    return WorkspaceResourceGroup.begin(identity);
                });
                nativeGroup.requireHeld(group.identity());
                if (group.phase() == WorkspaceResourceGroup.Phase.SETTLED_TERMINAL) {
                    var original = WorkspaceResourceGroup.requireAttempt(group.identity(), WorkspaceResourceAttempt.read(operation.resolve("attempt.json")));
                    if (original.phase() != WorkspaceResourceAttempt.Phase.SETTLED) throw invalid();
                    settledKnown = true; handoff = checkedObservation(operation, original, authority);
                    verification = confirmed(handoff, authority) ? Optional.empty() : Optional.of(AppProtocol.GitTargetVerification.notStarted());
                    nativeGroup.release(group.identity()); retained = false;
                    return new Result(handoff, verification, true, false, Optional.empty());
                }
                nativeGroup.retain(group.identity());
                if (group.phase() == WorkspaceResourceGroup.Phase.PREPARING) {
                    var preparing = group;
                    group = store.withResourceControl(committed, () ->
                            WorkspaceResourceGroup.transition(preparing, WorkspaceResourceGroup.Phase.RETAINED));
                }
                // Mechanism setup has its own durable context before probe and shares this uninterrupted full W.
                // Existing RUNNING/UNKNOWN verifier state permits only original-domain cleanup.
                requireCurrentDeliveryAccess.run(); nativeGroup.requireHeld(group.identity());
                Path attemptPath = operation.resolve("attempt.json");
                boolean newAttempt = !Files.exists(attemptPath, LinkOption.NOFOLLOW_LINKS);
                Path rejection = operation.resolve("reviewed-workspace-mismatch.json");
                boolean rejected = GitResourceFiles.present(rejection);
                if (newAttempt && (rejected || GitResourceFiles.present(rejection.resolveSibling(rejection.getFileName() + ".preparing"))
                        || !reviewedWorkspaceMatches.getAsBoolean())) {
                    // Bind this Host decision before publishing any executable attempt. Resume the same decision after a crash.
                    WorkspaceResourcePreparation.writeExact(rejection, authority.canonicalBytes());
                    rejected = true;
                }
                if (!rejected) prepareMechanism.run();
                var exactGroup = group;
                var attempt = store.withResourceControl(committed, () -> {
                    requireCurrentDeliveryAccess.run();
                    WorkspaceResourcePreparation.writeExact(operation.resolve("delivery-authority.json"), authority.canonicalBytes());
                    if (!newAttempt) {
                        var existing = WorkspaceResourceGroup.requireAttempt(exactGroup.identity(), WorkspaceResourceAttempt.read(attemptPath));
                        requireRuntime(existing.binding()); return existing;
                    }
                    Path gate = operation.resolve("execution.lock"); UUID gateId;
                    if (!Files.exists(gate, LinkOption.NOFOLLOW_LINKS)) {
                        gateId = UUID.randomUUID(); byte[] bytes = gateId.toString().getBytes(StandardCharsets.US_ASCII);
                        try (var channel = FileChannel.open(gate, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                                ProductStoreLifecycle.privateAttributes(operation, false))) {
                            var buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
                        }
                        OwnerPrivateStateFiles.forceDirectory(operation);
                    } else gateId = UUID.fromString(new String(ProductStoreLifecycle.read(gate, 64), StandardCharsets.US_ASCII));
                    var i = exactGroup.identity(); var runtime = worker.binding();
                    var binding = new WorkspaceResourceAttempt.Binding(i.storeId(), i.ownerSessionId(), i.ownerKey(), i.resourceOperationId(),
                            i.planDigest(), i.groupId(), i.digest(), i.attemptId(), i.action(), gateId, WorkspaceResourceAttempt.fileIdentity(gate),
                            runtime.workerBuildDigest(), runtime.policyDigest(), runtime.platformBinding(), Optional.of(authority));
                    return new WorkspaceResourceAttempt.State(binding, WorkspaceResourceAttempt.Phase.PREPARED, Optional.empty(), Optional.empty());
                });
                if (newAttempt) {
                    // W -> original gate only; no T/P remains while acquiring the worker's gate.
                    var initial = rejected ? attempt.revoked() : attempt;
                    OwnerPrivateStateFiles.withExistingLock(operation.resolve("execution.lock"), "Original delivery gate", () -> {
                        WorkspaceResourcePreparation.writeExact(attemptPath, WorkspaceResourceAttempt.encode(initial)); return null;
                    });
                    if (!rejected) {
                        try { worker.execute(attemptPath, attempt.binding().attemptId()); }
                        catch (RuntimeException | Error failure) { diagnostic = failure; }
                    }
                }
                // Existing PREPARED can have a late writer: revoke/settle it, never dispatch again.
                try { worker.revokeAndSettle(attemptPath, attempt.binding().attemptId()); }
                catch (RuntimeException | Error failure) { diagnostic = combine(diagnostic, failure); }
                var settled = WorkspaceResourceGroup.requireAttempt(group.identity(), WorkspaceResourceAttempt.read(attemptPath));
                if (settled.phase() != WorkspaceResourceAttempt.Phase.SETTLED)
                    return new Result(Optional.empty(), verification, false, true, Optional.ofNullable(diagnostic));
                settledKnown = true; handoff = checkedObservation(operation, settled, authority);
                boolean terminal = definitelyUnstarted(settled, handoff);
                if (confirmed(handoff, authority)) {
                    // An exception may follow a persisted RUNNING attempt; absence must never be converted to NOT_STARTED.
                    verification = Optional.empty(); requireCurrentDeliveryAccess.run(); nativeGroup.requireHeld(group.identity());
                    var verified = Objects.requireNonNull(verifier.apply(receipt)); var status = verified.status();
                    if (status == AppProtocol.GitTargetVerificationStatus.NOT_REQUIRED || status == AppProtocol.GitTargetVerificationStatus.NOT_STARTED
                            || !authority.reviewedTreeOid().equals(verified.targetTreeOid()))
                        throw new IllegalStateException("delivery.target-verification-unconfirmed");
                    verification = Optional.of(verified);
                    terminal = status == AppProtocol.GitTargetVerificationStatus.PASSED || status == AppProtocol.GitTargetVerificationStatus.FAILED;
                }
                if (terminal) {
                    store.withResourceControl(committed, () ->
                            WorkspaceResourceGroup.transition(exactGroup, WorkspaceResourceGroup.Phase.SETTLED_TERMINAL));
                    nativeGroup.release(group.identity()); retained = false;
                }
                return new Result(handoff, verification, true, retained, Optional.ofNullable(diagnostic));
            }
        } catch (IOException | RuntimeException failure) {
            return new Result(handoff, verification, settledKnown, retained, Optional.of(combine(diagnostic, failure)));
        }
    }

    /** Recovery has only the original retained group; cleanup cannot create a replacement or release unknown W. */
    void cleanupOriginal(WorkspaceResourcePreparation.CommittedResourcePlan committed,WorkspaceResourceDeliveryAuthority authority,
            Runnable cleanup) {
        authority.validateAgainst(committed.plan());requireCurrentDeliveryAccess.run();Path operation=operation(committed,authority);
        try {
            var original=requireOriginalGroup(committed,authority,WorkspaceResourceGroup.read(operation.resolve("group.json")));
            if(original.phase()==WorkspaceResourceGroup.Phase.SETTLED_TERMINAL)return;
            try(var group=store.acquireDeliveryGroup(committed,authority,Optional.of(original.identity()))){
                var current=requireOriginalGroup(committed,authority,WorkspaceResourceGroup.read(operation.resolve("group.json")));
                if(!current.equals(original))throw invalid();
                requireCurrentDeliveryAccess.run();group.requireHeld(original.identity());group.retain(original.identity());cleanup.run();
            }
        }catch(IOException failure){throw new IllegalStateException("delivery.original-cleanup-unavailable",failure);}
    }

    /** Exact settled observations only; no gate, resource grant, attempt or verifier is created. */
    Optional<WorkspaceResourceAttempt.ObservedResult> observe(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceDeliveryAuthority authority) {
        authority.validateAgainst(committed.plan()); requireCurrentDeliveryAccess.run(); Path operation = operation(committed, authority);
        try {
            if (!Files.exists(operation.resolve("attempt.json"), LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            var group = requireOriginalGroup(committed, authority, WorkspaceResourceGroup.read(operation.resolve("group.json")));
            var attempt = WorkspaceResourceGroup.requireAttempt(group.identity(), WorkspaceResourceAttempt.read(operation.resolve("attempt.json")));
            return attempt.phase() == WorkspaceResourceAttempt.Phase.SETTLED ? checkedObservation(operation, attempt, authority) : Optional.empty();
        } catch (IOException failure) { throw new IllegalStateException("delivery.original-observation-unavailable", failure); }
    }

    private static boolean definitelyUnstarted(WorkspaceResourceAttempt.State settled, Optional<WorkspaceResourceAttempt.ObservedResult> observed) {
        if (observed.isEmpty()) return settled.enteredDomainIdentity().isEmpty();
        var facts = observed.orElseThrow().facts();
        return observed.orElseThrow().outcome().equals("FAILED") && "NOT_STARTED".equals(facts.get("phase"))
                && Boolean.FALSE.equals(facts.get("objectImportStarted"));
    }
    private static boolean confirmed(Optional<WorkspaceResourceAttempt.ObservedResult> observed, WorkspaceResourceDeliveryAuthority authority) {
        if (observed.isEmpty()) return false; var result = observed.orElseThrow(); var facts = result.facts();
        return result.outcome().equals("SUCCESS") && "CONFIRMED".equals(facts.get("phase"))
                && authority.reviewedCommitOid().equals(facts.get("destinationHead")) && authority.reviewedTreeOid().equals(facts.get("destinationTree"))
                && Boolean.TRUE.equals(facts.get("destinationClean")) && Boolean.TRUE.equals(facts.get("refUpdated"));
    }
    private static Optional<WorkspaceResourceAttempt.ObservedResult> checkedObservation(Path operation, WorkspaceResourceAttempt.State attempt,
            WorkspaceResourceDeliveryAuthority authority) throws IOException {
        Path rejection = operation.resolve("reviewed-workspace-mismatch.json");
        if (GitResourceFiles.present(rejection)) {
            if (attempt.phase() != WorkspaceResourceAttempt.Phase.SETTLED || attempt.enteredDomainIdentity().isPresent()
                    || attempt.observedResult().isPresent() || !Arrays.equals(authority.canonicalBytes(),
                            ProductStoreLifecycle.read(rejection, WorkspaceResourceDeliveryAuthority.MAX_DOCUMENT_BYTES))) throw invalid();
            return Optional.of(new WorkspaceResourceAttempt.ObservedResult("FAILED", Map.of("authorityDigest", authority.digest(),
                    "phase", "NOT_STARTED", "objectImportStarted", false, "reason", "session.git-reviewed-workspace-mismatch")));
        }
        var observed = attempt.observedResult();
        if (observed.isPresent() && !authority.digest().equals(observed.orElseThrow().facts().get("authorityDigest"))) throw invalid();
        return observed;
    }
    private static void requireReceipt(WorkspaceResourceDeliveryAuthority authority, AppProtocol.GitCommitReceipt receipt) {
        if (!authority.originalDeliveryOperationId().equals(receipt.operationId()) || !authority.deliverySessionId().value().equals(receipt.sessionId())
                || !authority.runId().equals(receipt.runId()) || !authority.reviewedCommitOid().equals(receipt.commitOid())
                || !authority.reviewedTreeOid().equals(receipt.treeOid()) || !authority.expectedOldOid().equals(receipt.parentOid())
                || !authority.originalCommitReceiptDigest().equals(WorkspaceResourceDeliveryAuthority.commitReceiptDigest(receipt))) throw invalid();
    }
    private Path operation(WorkspaceResourcePreparation.CommittedResourcePlan committed, WorkspaceResourceDeliveryAuthority authority) {
        return WorkspaceResourceGroup.operationDirectory(store.resourceDataDirectory(), committed.plan().ownerKey(),
                committed.plan().resourceOperationId(), Optional.of(authority));
    }
    private static WorkspaceResourceGroup.State requireOriginalGroup(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceDeliveryAuthority authority, WorkspaceResourceGroup.State group) {
        var i = group.identity(); var p = committed.plan();
        if (!i.storeId().equals(p.storeId()) || !i.ownerSessionId().equals(p.ownerSessionId()) || !i.ownerKey().equals(p.ownerKey())
                || !i.resourceOperationId().equals(p.resourceOperationId()) || !i.planDigest().equals(committed.digest())
                || i.action() != WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF || !i.deliveryAuthority().equals(Optional.of(authority))
                || !i.requiredWorkspaces().equals(authority.requiredWorkspaces())) throw invalid(); return group;
    }
    private void requireRuntime(WorkspaceResourceAttempt.Binding original) {
        var current = worker.binding();
        if (!original.workerBuildDigest().equals(current.workerBuildDigest()) || !original.policyDigest().equals(current.policyDigest())
                || !original.platformBinding().equals(current.platformBinding())) throw new IllegalStateException("delivery.original-worker-unavailable");
    }
    private void makeOperationDirectories(Path operation) throws IOException {
        Path resources = store.resourceDataDirectory().resolve("resources");
        for (Path directory : List.of(operation.getParent().getParent(), operation.getParent(), operation)) {
            if (!directory.startsWith(resources)) throw invalid();
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(directory, ProductStoreLifecycle.privateAttributes(directory.getParent(), true));
            if (!directory.toRealPath().equals(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw invalid();
            OwnerPrivateStateFiles.requirePrivate(directory, "Original delivery control");
            OwnerPrivateStateFiles.forceDirectory(directory); OwnerPrivateStateFiles.forceDirectory(directory.getParent());
        }
    }
    private static Throwable combine(Throwable prior, Throwable next) { if (prior == null) return next; if (prior != next) prior.addSuppressed(next); return prior; }
    private static IllegalStateException invalid() { return new IllegalStateException("delivery.original-binding-invalid"); }
}
