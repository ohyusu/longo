package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionAccess;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import io.github.ohyusu.longo.code.workspace.PreparedFilePatch;
import io.github.ohyusu.longo.code.workspace.PatchJournal;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.CommandTool;
import io.github.ohyusu.longo.code.execution.CommandSettlement;
import io.github.ohyusu.longo.code.execution.TrustedVerifierSpec;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

/**
 * Resolves original Workspace relationships within one trusted, registered execution domain.
 * This internal facade does not allocate a Session, grant execution, or recover a writer.
 */
final class WorkspaceExecutionResources {
    enum Access { READ, PREPARE_MUTATION, PREPARE_COMMAND, APPLY_MUTATION, OBSERVE_MUTATION, APPLY_COMMAND, OBSERVE_COMMAND }

    @FunctionalInterface
    interface CurrentAccess {
        void require(SessionRef session, Access access);
    }

    /** Trusted, synchronous observation only. The reader must neither write nor retain the paths. */
    @FunctionalInterface
    interface PreparedReader<T> {
        T read(WorkspacePaths paths) throws IOException;
    }

    private final ProductResourceStore store;
    private final WorkspaceResourceCreation creation;
    private final UUID registeredStoreId;
    private final String executionDomainRef;
    private final CurrentAccess currentAccess;
    private final java.util.concurrent.ConcurrentMap<SessionRef, Binding> authenticatedOriginals = new java.util.concurrent.ConcurrentHashMap<>();

    /** All arguments come from deployment registration, never from a tool or HTTP request. */
    WorkspaceExecutionResources(ProductResourceStore registeredStore, SessionAccess originalAuthority,
            String registeredExecutionDomainRef, CurrentAccess currentAccess) {
        this.store = Objects.requireNonNull(registeredStore, "registeredStore");
        this.creation = new WorkspaceResourceCreation(originalAuthority);
        this.registeredStoreId = store.storeId();
        this.executionDomainRef = WireScalars.digest(registeredExecutionDomainRef, "executionDomainRef");
        this.currentAccess = Objects.requireNonNull(currentAccess, "currentAccess");
    }

    /**
     * The caller supplies only the original invocation's complete Session reference. The retained
     * creation lookup, current authority observation and registered store determine every path.
     */
    CompletionStage<Binding> resolveOriginal(SessionRef originalSession, Access access) {
        Objects.requireNonNull(originalSession, "originalSession");
        Objects.requireNonNull(access, "access");
        currentAccess.require(originalSession, access);
        return resolveRetained(originalSession).thenApply(binding -> {
            requireReady(binding);
            currentAccess.require(originalSession, access);
            return binding;
        });
    }

    /** Authenticates the retained creation outside a Session transaction; neither READY nor a write grant is inferred. */
    CompletionStage<Binding> resolveRetained(SessionRef originalSession) {
        Objects.requireNonNull(originalSession, "originalSession");
        return creation.recover(store, ProductSessionIdentity.alias(originalSession)).thenApply(committed -> {
            var binding = new Binding(originalSession, executionDomainRef, committed);
            requireRegistered(binding);
            authenticatedOriginals.compute(originalSession, (key, prior) -> {
                if (prior != null && !prior.sameOriginal(binding)) throw new IllegalStateException("workspace.original-binding-changed");
                return binding;
            });
            return binding;
        });
    }

    /**
     * Safe inside the original Session transaction: only the already authenticated local relationship
     * is read. Hosts must preload it outside transactions on restart. This never calls SessionAccess.
     */
    Binding historical(SessionRef originalSession) {
        Binding original = authenticatedOriginals.get(Objects.requireNonNull(originalSession));
        if (original == null) throw new IllegalStateException("workspace.original-binding-not-preloaded");
        requireRegistered(original);
        var retained = store.readCommittedResourcePlan(ProductSessionIdentity.alias(originalSession), original.committed.creation());
        var current = new Binding(originalSession, executionDomainRef, retained);
        if (!original.sameOriginal(current)) throw new IllegalStateException("workspace.original-binding-changed");
        return current;
    }

    /** A retained binding is an identity, not a current permission or a substitute creation receipt. */
    CompletionStage<Binding> revalidateOriginal(Binding original, Access access) {
        requireRegistered(Objects.requireNonNull(original, "original"));
        return resolveOriginal(original.sessionRef(), access).thenApply(current -> {
            if (!original.sameOriginal(current))
                throw new IllegalStateException("workspace.original-binding-changed");
            return current;
        });
    }

    /** Rechecks local facts under an already held W; current Session permission must be observed before acquiring W. */
    void requireLocalReady(Binding original, Access access) {
        requireRegistered(Objects.requireNonNull(original, "original"));
        var current = historical(original.sessionRef());
        if (!original.sameOriginal(current)) throw new IllegalStateException("workspace.original-binding-changed");
        requireReady(current);
        currentAccess.require(current.sessionRef(), Objects.requireNonNull(access, "access"));
    }

    /**
     * Holds the existing complete target W set only for a synchronous, non-mutating preparation.
     * No CodeWorkspace is constructed: opening it can recover a journal and mutate files.
     * This short lease must never be used as a worker claim or released as evidence of writer exit.
     */
    <T> CompletionStage<T> withPreparedObservation(Binding original, Access access, PreparedReader<T> reader) {
        Objects.requireNonNull(reader, "reader");
        return revalidateOriginal(original, access).thenApply(current -> {
            try (var held = store.acquireReviewedDeliveryCommit(current.committed)) {
                held.requireHeld(current.requiredWorkspaces());
                requireReady(current);
                currentAccess.require(current.sessionRef(), access);
                T value = reader.read(WorkspacePaths.open(current.committed.plan().executionWorkspace()));
                held.requireHeld(current.requiredWorkspaces());
                return value;
            } catch (IOException unavailable) {
                throw new IllegalStateException("workspace.prepared-observation-unavailable", unavailable);
            }
        });
    }

    /** Actual native dispatch identity supplied by the first-party runtime; this value alone grants no execution. */
    WorkspaceOperationIdentity operation(Binding binding, String transactionDomainRef, String runId, String effectId,
            String preparedRef) {
        requireRegistered(binding);
        String occurrence = WorkspaceOperationIdentity.occurrenceDigest(transactionDomainRef, runId, effectId);
        Path artifacts = store.resourceDataDirectory().resolve("resources").resolve(binding.committed.plan().ownerKey())
                .resolve("coding").resolve(occurrence.substring(7)).resolve("artifacts");
        return new WorkspaceOperationIdentity(binding.sessionRef(), binding.storeId(), binding.resourceOperationId(),
                binding.planDigest(), binding.executionDomainRef(), transactionDomainRef, runId, effectId, preparedRef,
                binding.committed.originalPackage(), artifacts, binding.requiredWorkspaces());
    }

    Path artifactRoot(Binding original) {
        requireRegistered(original);
        return store.resourceDataDirectory().resolve("resources").resolve(original.committed.plan().ownerKey()).resolve("coding");
    }

    /** Let the filesystem apply the process creation mask without touching the reviewed workspace. */
    Set<PosixFilePermission> newFilePermissions(Binding original) throws IOException {
        requireRegistered(original);
        Path expected = original.committed.originalPackage();
        Path directory = OwnerPrivateStateFiles.existingPrivateDirectory(expected, "Original Workspace resource package");
        if (!expected.equals(directory)) throw new IOException("Original Workspace resource package path changed");
        Path probe = Files.createTempFile(directory, ".file-mode-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-rw-rw-")));
        try {
            return Files.getPosixFilePermissions(probe, LinkOption.NOFOLLOW_LINKS);
        } finally {
            Files.delete(probe);
        }
    }

    CompletionStage<PatchJournal.PreparedObservation> applyPrepared(Binding original, WorkspaceOperationIdentity operation,
            ToolInvocation invocation, PreparedFilePatch patch, String expectedWorkspaceDigest, Runnable authorityGuard,
            java.time.Clock clock, java.time.Duration retention, FaultInjector faults) {
        Objects.requireNonNull(authorityGuard); Objects.requireNonNull(clock); Objects.requireNonNull(retention); Objects.requireNonNull(faults);
        requireOperation(original, operation);
        // The synchronous Durable executor owns a thread-scoped native invocation. Authorization may
        // complete elsewhere, but target execution must remain on this original invocation thread.
        var authorized = revalidateOriginal(original, Access.APPLY_MUTATION).toCompletableFuture().join();
        return java.util.concurrent.CompletableFuture.completedFuture(authorized).thenApply(current -> {
            try (var held = store.acquireManagedOperation(current.committed, operation)) {
                WorkspacePaths paths = WorkspacePaths.open(current.committed.plan().executionWorkspace());
                var observed = PatchJournal.observePrepared(paths, operation.artifactDirectory(), invocation,
                        operation.occurrenceDigest(), operation.preparedRef(), patch);
                if (held.retainedOnEntry() || !observed.journalState().equals("ABSENT")) {
                    if (observed.outcome() == PatchJournal.PreparedOutcome.COMPLETED) held.releaseCompleted(observed);
                    return observed;
                }
                Runnable guard = () -> {
                    held.requireHeld(); requireReady(current); currentAccess.require(current.sessionRef(), Access.APPLY_MUTATION);
                    authorityGuard.run();
                };
                guard.run();
                var tree = WorkspaceEvidence.captureTree(paths, operation.artifactDirectory(), FaultInjector.NONE);
                if (!tree.complete() || !("sha256:" + tree.digest()).equals(expectedWorkspaceDigest))
                    throw new IllegalStateException("workspace.prepared-tree-changed");
                PreparedFilePatch.prepare(paths, patch.changes());
                held.retain();
                // Any uncertain exit after retain keeps the complete W set, including a crash before journal creation.
                prepareOperationArtifacts(operation, "Original Workspace operation artifacts");
                guard.run();
                var journal = PatchJournal.openPreparedWriter(paths, operation.artifactDirectory(), clock, retention, faults);
                var result = journal.applyPrepared(invocation, operation.occurrenceDigest(), operation.preparedRef(), patch, guard);
                if (result.outcome() == PatchJournal.PreparedOutcome.COMPLETED) held.releaseCompleted(result);
                return result;
            } catch (IOException unavailable) { throw new IllegalStateException("workspace.original-write-unconfirmed", unavailable); }
        });
    }

    /** Reconciliation reads the original journal and can release only a confirmed completed original. Never invokes a writer. */
    CompletionStage<PatchJournal.PreparedObservation> observePrepared(Binding original, WorkspaceOperationIdentity operation,
            ToolInvocation invocation, PreparedFilePatch patch) {
        requireOperation(original, operation);
        currentAccess.require(original.sessionRef(), Access.OBSERVE_MUTATION);
        var resolved = resolveRetained(original.sessionRef()).toCompletableFuture().join();
        return java.util.concurrent.CompletableFuture.completedFuture(resolved).thenApply(current -> {
            if (!original.sameOriginal(current)) throw new IllegalStateException("workspace.original-binding-changed");
            try (var held = store.acquireManagedOperation(current.committed, operation)) {
                currentAccess.require(current.sessionRef(), Access.OBSERVE_MUTATION);
                var observed = PatchJournal.observePrepared(WorkspacePaths.open(current.committed.plan().executionWorkspace()),
                        operation.artifactDirectory(), invocation, operation.occurrenceDigest(), operation.preparedRef(), patch);
                if (observed.outcome() == PatchJournal.PreparedOutcome.COMPLETED) held.releaseCompleted(observed);
                return observed;
            } catch (IOException unavailable) { throw new IllegalStateException("workspace.original-observation-unavailable", unavailable); }
        });
    }

    /** Dispatches only a fresh original under the complete retained W; existing ownership only permits observation. */
    CompletionStage<CommandSettlement.PreparedObservation> executePrepared(Binding original,
            WorkspaceOperationIdentity operation, ToolInvocation invocation, TrustedVerifierSpec spec,
            String expectedWorkspaceDigest, ManagedWorkspaceCommandConfiguration configuration,
            ToolExecutionContext context, Runnable authorityGuard, java.time.Clock clock,
            java.time.Duration retention, FaultInjector faults) {
        requireOperation(original, operation);
        Objects.requireNonNull(configuration); Objects.requireNonNull(context); Objects.requireNonNull(authorityGuard);
        var current = revalidateOriginal(original, Access.APPLY_COMMAND).toCompletableFuture().join();
        try (var held = store.acquireManagedOperation(current.committed, operation)) {
            var paths = WorkspacePaths.open(current.committed.plan().executionWorkspace());
            var observed = CommandTool.observePrepared(paths, operation.artifactDirectory(),
                    operation.occurrenceDigest().substring(7), operation.preparedRef(), spec.originalCommandDigest());
            if (held.retainedOnEntry() || !observed.checkpointState().equals("ABSENT")) {
                if (observed.writerSettled()) held.releaseSettled(observed);
                return java.util.concurrent.CompletableFuture.completedFuture(observed);
            }
            Runnable guard = () -> {
                held.requireHeld(); requireReady(current); currentAccess.require(current.sessionRef(), Access.APPLY_COMMAND);
                authorityGuard.run();
            };
            guard.run();
            var execution = new CommandTool.PreparedExecution(paths, operation.artifactDirectory(), configuration.runner(),
                    configuration.executionHome(), configuration.executionTemporaryDirectory(), configuration.shellEnabled(),
                    configuration.maximumDuration(), configuration.projectBuildSystem(), expectedWorkspaceDigest,
                    operation.occurrenceDigest().substring(7), operation.preparedRef(), clock, retention, faults);
            held.retain();
            // From this point, a missing checkpoint is uncertainty, never permission to rerun or free W.
            prepareOperationArtifacts(operation, "Original Workspace command artifacts");
            var result = CommandTool.executePrepared(execution, spec, invocation, context, guard);
            if (result.writerSettled()) held.releaseSettled(result);
            return java.util.concurrent.CompletableFuture.completedFuture(result);
        } catch (IOException unavailable) { throw new IllegalStateException("workspace.original-command-unconfirmed", unavailable); }
    }

    /** Reads only the original process checkpoint; a terminal logical result alone cannot release W. */
    CompletionStage<CommandSettlement.PreparedObservation> observePrepared(Binding original,
            WorkspaceOperationIdentity operation, String commandDigest) {
        return observePrepared(original,operation,commandDigest,()->{});
    }
    CompletionStage<CommandSettlement.PreparedObservation> observePrepared(Binding original,
            WorkspaceOperationIdentity operation,String commandDigest,Runnable retainOriginalMaterial) {
        requireOperation(original, operation);
        currentAccess.require(original.sessionRef(), Access.OBSERVE_COMMAND);
        var current = resolveRetained(original.sessionRef()).toCompletableFuture().join();
        if (!original.sameOriginal(current)) throw new IllegalStateException("workspace.original-binding-changed");
        try (var held = store.acquireManagedOperation(current.committed, operation)) {
            currentAccess.require(current.sessionRef(), Access.OBSERVE_COMMAND);
            held.requireHeld();retainOriginalMaterial.run();
            var observed = CommandTool.observePrepared(WorkspacePaths.open(current.committed.plan().executionWorkspace()),
                    operation.artifactDirectory(), operation.occurrenceDigest().substring(7), operation.preparedRef(), commandDigest);
            if (observed.writerSettled()) held.releaseSettled(observed);
            return java.util.concurrent.CompletableFuture.completedFuture(observed);
        } catch (IOException unavailable) { throw new IllegalStateException("workspace.original-command-observation-unavailable", unavailable); }
    }

    /** Retains the fixed original operation layout before a target can publish completion and release W. */
    private void prepareOperationArtifacts(WorkspaceOperationIdentity operation, String label) throws IOException {
        Path root = store.resourceDataDirectory().toRealPath();
        Path artifacts = OwnerPrivateStateFiles.privateDirectory(operation.artifactDirectory(), label);
        if (!artifacts.equals(operation.artifactDirectory()) || !artifacts.startsWith(root) || artifacts.equals(root)) {
            throw new IOException("Original Workspace artifact path changed");
        }
        // requireOperation bound this path to resources/<owner>/coding/<occurrence>/artifacts.
        // The registered store owns this finite chain; Code owns only the artifact root and workspace changes.
        for (Path directory = artifacts; ; directory = directory.getParent()) {
            OwnerPrivateStateFiles.forceDirectory(directory);
            if (directory.equals(root)) return;
        }
    }

    private void requireOperation(Binding original, WorkspaceOperationIdentity operation) {
        requireRegistered(original);
        if (!operation.equals(operation(original, operation.transactionDomainRef(), operation.runId(), operation.effectId(), operation.preparedRef())))
            throw new IllegalStateException("workspace.original-operation-mismatch");
    }

    private void requireRegistered(Binding binding) {
        var plan = binding.committed.plan();
        if (!registeredStoreId.equals(store.storeId()) || !registeredStoreId.equals(plan.storeId())
                || !executionDomainRef.equals(binding.executionDomainRef)
                || !binding.sessionRef.equals(binding.committed.creation().session())
                || !ProductSessionIdentity.alias(binding.sessionRef).equals(plan.ownerSessionId()))
            throw new IllegalStateException("workspace.registered-binding-mismatch");
        plan.requireLayout(store.resourceDataDirectory());
    }

    private void requireReady(Binding binding) {
        try {
            store.withResourceControl(binding.committed, () -> {
                byte[] metadata = ProductStoreLifecycle.read(binding.committed.originalPackage().resolve("metadata.json"),
                        WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
                WorkspaceResourcePreparation.requireMetadataBinding(metadata, binding.committed.plan(),
                        binding.committed.digest());
                var relation = WorkspaceResourceDocuments.object(WorkspaceResourceDocuments.read(metadata,
                        WorkspaceResourcePlan.MAX_DOCUMENT_BYTES), "resourceRelation");
                if (!WorkspaceResourceDocuments.string(relation, "workspacePreparation").equals("READY"))
                    throw new IllegalStateException("session.workspace-not-ready");
                for (Path path : binding.requiredWorkspaces()) {
                    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path))
                        throw new IllegalStateException("workspace.registered-path-changed");
                }
                return null;
            });
        } catch (IOException unavailable) {
            throw new IllegalStateException("workspace.original-binding-unavailable", unavailable);
        }
    }

    /** No public constructor or filesystem path; adapters may project these exact identity fields. */
    static final class Binding {
        private final SessionRef sessionRef;
        private final String executionDomainRef;
        private final WorkspaceResourcePreparation.CommittedResourcePlan committed;

        private Binding(SessionRef sessionRef, String executionDomainRef,
                WorkspaceResourcePreparation.CommittedResourcePlan committed) {
            this.sessionRef = sessionRef;
            this.executionDomainRef = executionDomainRef;
            this.committed = committed;
        }

        SessionRef sessionRef() { return sessionRef; }
        UUID storeId() { return committed.plan().storeId(); }
        UUID resourceOperationId() { return committed.plan().resourceOperationId(); }
        String planDigest() { return "sha256:" + committed.digest(); }
        String executionDomainRef() { return executionDomainRef; }

        private List<Path> requiredWorkspaces() {
            var plan = committed.plan();
            return List.of(plan.targetRepositoryRoot(), plan.targetGitDirectory(), plan.executionWorkspace());
        }

        private boolean sameOriginal(Binding other) {
            return sessionRef.equals(other.sessionRef) && executionDomainRef.equals(other.executionDomainRef)
                    && committed.plan().equals(other.committed.plan()) && committed.digest().equals(other.committed.digest())
                    && committed.originalPackage().equals(other.committed.originalPackage())
                    && committed.creation().lookup().equals(other.committed.creation().lookup())
                    && committed.creation().command().equals(other.committed.creation().command())
                    && committed.creation().receiptDigest().equals(other.committed.creation().receiptDigest());
        }

        @Override public String toString() { return "WorkspaceExecutionBinding[redacted]"; }
    }
}
