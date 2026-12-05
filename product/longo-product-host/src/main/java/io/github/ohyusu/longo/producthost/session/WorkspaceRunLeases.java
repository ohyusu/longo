package io.github.ohyusu.longo.producthost.session;

import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.failure;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.List;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Acquires the same workspace authority for Local, Durable and Product mutation paths.
 */
public final class WorkspaceRunLeases {
    private static final Set<Path> JVM_WORKSPACE_RUNS = ConcurrentHashMap.newKeySet();
    private static final Set<RunLease> FAILED_ACQUISITIONS = ConcurrentHashMap.newKeySet();

    private WorkspaceRunLeases() {
    }

    public static RunLease acquireRunLease(Path executionWorkspace) {
        return acquire(executionWorkspace, true, Optional.empty())
            .orElseThrow(WorkspaceRunLeases::sessionRunActive);
    }

    public static Optional<RunLease> tryAcquireRunLease(Path executionWorkspace) {
        return acquire(executionWorkspace, false, Optional.empty());
    }

    /**
     * Reattaches only the exact retained occurrence; never expires an offline claim.
     */
    public static RunLease resumeRunLease(Path executionWorkspace, UUID occurrence) {
        return acquire(executionWorkspace, true, Optional.of(Objects.requireNonNull(occurrence)))
            .orElseThrow(WorkspaceRunLeases::sessionRunActive);
    }

    /** Acquires the original workspace identity for retirement, including an already removed checkout. */
    public static RunLease acquireDeletionLease(Path executionWorkspace) {
        return acquire(executionWorkspace, true, Optional.empty(), true)
            .orElseThrow(WorkspaceRunLeases::sessionRunActive);
    }

    static Optional<RunLease> acquire(Path executionWorkspace, boolean required,
            Optional<UUID> occurrence) {
        return acquire(executionWorkspace, required, occurrence, false);
    }

    private static Optional<RunLease> acquire(Path executionWorkspace, boolean required,
            Optional<UUID> occurrence, boolean deletion) {
        RunLease[] acquired = new RunLease[1];
        try {
            Path requested = Objects.requireNonNull(executionWorkspace, "executionWorkspace");
            Path workspace = deletion ? OwnerPrivateStateFiles.prospectiveRealPath(requested) : requested.toRealPath();
            if (deletion && !workspace.equals(requested)) {
                throw new IllegalStateException("Task deletion requires its original canonical workspace");
            }
            Path authority = ProductWorkspaceOccupancy.authorityDirectory();
            Optional<RunLease> result = OwnerPrivateStateFiles.withLock(
                    authority.resolve("inventory.lock"), "Workspace inventory lock", () -> {
                WorkspaceOccupancyIndex index = WorkspaceOccupancyIndex.load(authority, JVM_WORKSPACE_RUNS);
                if (index.overlaps(workspace) || index.unknownLocalOwner(workspace)) {
                    return unavailableRunLease(required);
                }
                Optional<RunLease> lease =
                        acquireExact(ProductWorkspaceOccupancy.lockPath(authority, workspace), required, occurrence);
                if (lease.isPresent()) {
                    acquired[0] = lease.orElseThrow();
                    index.retain(workspace);
                }
                return lease;
            });
            // The exact OS lease now excludes competing mutations. Runtime recovery
            // must not hold the global inventory lock while waiting for its backend.
            if (result.isPresent()) {
                result.orElseThrow().reconcileOciExecution();
            }
            return result;
        } catch (IOException | RuntimeException | Error failure) {
            if (acquired[0] != null) {
                try {
                    acquired[0].close();
                } catch (RuntimeException | Error close) {
                    failure.addSuppressed(close);
                    if (!acquired[0].isReleased()) {
                        FAILED_ACQUISITIONS.add(acquired[0]);
                    }
                }
            }
            if (failure instanceof IOException io) {
                throw failure("session.workspace-inventory-unavailable",
                        "Could not verify overlapping workspace ownership", io);
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw (Error) failure;
        }
    }

    /** One original inventory admission for a read-only source operation's complete existing W set. */
    static SourceGroup acquireSourceGroup(List<Path> required) {
        List<Path> paths = required.stream().map(path -> {
            try {
                Path real = path.toRealPath();
                if (!real.equals(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    throw new IllegalArgumentException("Source W identity is not canonical");
                return real;
            } catch (IOException failure) {
                throw new IllegalStateException("Source W is unavailable", failure);
            }
        }).distinct().sorted(Comparator.comparing(Path::toString)).toList();
        if (paths.isEmpty() || paths.size() > 3) throw new IllegalArgumentException("Source W set is invalid");
        List<RunLease> leases = new ArrayList<>();
        try {
            Path authority = ProductWorkspaceOccupancy.authorityDirectory();
            return OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"), "Workspace inventory lock", () -> {
                WorkspaceOccupancyIndex index = WorkspaceOccupancyIndex.load(authority, JVM_WORKSPACE_RUNS);
                for (Path path : paths) {
                    if (index.overlaps(path) || index.unknownLocalOwner(path)) throw sessionRunActive();
                    Path lock = ProductWorkspaceOccupancy.lockPath(authority, path);
                    // Resource admission never reconciles or releases another execution domain.
                    if (ProductWorkspaceOccupancy.read(lock).isPresent()
                            || ProductWorkspaceOccupancy.readOciExecution(lock).isPresent()
                            || WorkspaceResourceGroup.readClaim(lock).isPresent()) throw sessionRunActive();
                }
                for (Path path : paths) leases.add(acquireExact(ProductWorkspaceOccupancy.lockPath(authority, path),
                        true, Optional.empty()).orElseThrow());
                index.retainAll(paths);
                return new SourceGroup(paths, List.copyOf(leases));
            });
        } catch (IOException | RuntimeException | Error failure) {
            closeGroup(leases, failure);
            if (failure instanceof IOException io) throw new IllegalStateException("Source W acquisition is uncertain", io);
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw (Error) failure;
        }
    }

    /** Complete original plan group, including its fixed absent target. Only exact original recovery bypasses retained ownership. */
    static ResourceGroupLease acquireResourceGroup(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceAttempt.Action action, Optional<WorkspaceResourceGroup.Identity> originalGroup) {
        return acquireResourceGroup(committed,action,Optional.empty(),originalGroup);
    }
    static ResourceGroupLease acquireResourceGroup(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceAttempt.Action action,Optional<WorkspaceResourceDeliveryAuthority> delivery,
            Optional<WorkspaceResourceGroup.Identity> originalGroup) {
        var plan = committed.plan();
        List<Path> paths = WorkspaceResourceGroup.required(plan, action,delivery);
        if (originalGroup.isPresent() && (!originalGroup.orElseThrow().requiredWorkspaces().equals(paths)
                || !originalGroup.orElseThrow().resourceOperationId().equals(plan.resourceOperationId())
                || !originalGroup.orElseThrow().planDigest().equals(committed.digest())
                || originalGroup.orElseThrow().action()!=action||!originalGroup.orElseThrow().deliveryAuthority().equals(delivery)))
            throw new IllegalArgumentException("Original resource group does not belong to the committed plan");
        for (Path path : paths) {
            try {
                if (!OwnerPrivateStateFiles.prospectiveRealPath(path).equals(path))
                    throw new IllegalArgumentException("Committed resource path identity changed");
                if (Files.exists(path,LinkOption.NOFOLLOW_LINKS) && (!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)
                        || !path.toRealPath().equals(path))) throw new IllegalArgumentException("Committed resource directory changed");
            } catch (IOException failure) { throw new IllegalStateException("Committed resource path is unavailable", failure); }
        }
        var leases = new ArrayList<RunLease>();
        try {
            Path authority = ProductWorkspaceOccupancy.authorityDirectory();
            return OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"),"Workspace inventory lock",() -> {
                var index=WorkspaceOccupancyIndex.load(authority,JVM_WORKSPACE_RUNS);
                Set<Path> own=originalGroup.<Set<Path>>map(group -> Set.copyOf(group.requiredWorkspaces())).orElse(Set.of());
                for(Path path:paths) {
                    Path lock=ProductWorkspaceOccupancy.lockPath(authority,path);
                    if(index.overlapsExcluding(path,own)||index.unknownLocalOwner(path)
                            ||ProductWorkspaceOccupancy.read(lock).isPresent()||ProductWorkspaceOccupancy.readOciExecution(lock).isPresent())throw sessionRunActive();
                    var claim=WorkspaceResourceGroup.readClaim(lock);
                    if(claim.isPresent()&&(originalGroup.isEmpty()||!claim.orElseThrow().group().equals(originalGroup.orElseThrow())))throw sessionRunActive();
                }
                for(Path path:paths)leases.add(acquireExact(ProductWorkspaceOccupancy.lockPath(authority,path),true,Optional.empty(),originalGroup).orElseThrow());
                index.retainAll(paths);return new ResourceGroupLease(authority,paths,List.copyOf(leases));
            });
        } catch(IOException|RuntimeException|Error failure) {
            closeGroup(leases,failure);
            if(failure instanceof IOException io)throw new IllegalStateException("Resource W acquisition is uncertain",io);
            if(failure instanceof RuntimeException runtime)throw runtime;throw (Error)failure;
        }
    }

    static final class ResourceGroupLease implements AutoCloseable {
        private final Path authority; private final List<Path> paths; private final List<RunLease> leases;
        private boolean closed;
        private ResourceGroupLease(Path authority,List<Path> paths,List<RunLease> leases){this.authority=authority;this.paths=paths;this.leases=leases;}
        void requireHeld(WorkspaceResourceGroup.Identity identity) {
            if(closed||!paths.equals(identity.requiredWorkspaces()))throw new IllegalStateException("Original resource W group is unavailable");
            leases.forEach(RunLease::requireHeld);
        }
        void retain(WorkspaceResourceGroup.Identity identity) throws IOException {
            requireHeld(identity);
            OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"),"Workspace inventory lock",()->{
                for(Path path:paths)WorkspaceResourceGroup.retainClaim(ProductWorkspaceOccupancy.lockPath(authority,path),path,identity);
                return null;
            });
        }
        void release(WorkspaceResourceGroup.Identity identity) throws IOException {
            requireHeld(identity);
            WorkspaceResourceGroup.confirmTerminal(identity);
            OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"),"Workspace inventory lock",()->{
                for(Path path:paths)WorkspaceResourceGroup.releaseClaim(ProductWorkspaceOccupancy.lockPath(authority,path),identity);return null;
            });
        }
        @Override public void close(){if(closed)return;closed=true;Throwable failure=closeGroup(leases,null);if(failure instanceof RuntimeException r)throw r;if(failure instanceof Error e)throw e;}
    }

    /** This is not a retained worker grant: it only covers the in-process, non-Git-write admission phase. */
    static final class SourceGroup implements AutoCloseable {
        private final List<Path> paths;
        private final List<RunLease> leases;
        private boolean closed;
        private SourceGroup(List<Path> paths, List<RunLease> leases) {
            this.paths = paths; this.leases = leases;
        }
        void requireHeld(List<Path> expected) {
            List<Path> exact = expected.stream().distinct().sorted(Comparator.comparing(Path::toString)).toList();
            if (closed || !paths.equals(exact)) throw new IllegalStateException("Original source W group is unavailable");
            for (var lease : leases) lease.requireHeld();
            for (Path path : paths) {
                try {
                    if (!path.toRealPath().equals(path)) throw new IllegalStateException("Source W identity changed");
                } catch (IOException failure) { throw new IllegalStateException("Source W disappeared", failure); }
            }
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            Throwable failure = closeGroup(leases, null);
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
        }
    }

    /** Uses the existing admission documents for the complete W set, retaining the original native occurrence. */
    static ManagedGroup acquireManagedGroup(WorkspaceOperationIdentity original) {
        List<Path> paths = original.requiredWorkspaces();
        for (Path path : paths) {
            try {
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path))
                    throw new IllegalStateException("workspace.registered-path-changed");
            } catch (IOException unavailable) { throw new IllegalStateException("workspace.original-path-unavailable", unavailable); }
        }
        var leases = new ArrayList<RunLease>();
        try {
            Path authority = ProductWorkspaceOccupancy.authorityDirectory();
            return OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"), "Workspace inventory lock", () -> {
                var index = WorkspaceOccupancyIndex.load(authority, JVM_WORKSPACE_RUNS);
                boolean retained = false;
                for (Path path : paths) {
                    Path lock = ProductWorkspaceOccupancy.lockPath(authority, path);
                    if (index.overlapsExcluding(path, Set.copyOf(paths)) || index.unknownLocalOwner(path)
                            || ProductWorkspaceOccupancy.readOciExecution(lock).isPresent()
                            || WorkspaceResourceGroup.readClaim(lock).isPresent()) throw sessionRunActive();
                    var prior = ProductWorkspaceOccupancy.read(lock);
                    if (prior.isPresent()) {
                        if (!prior.orElseThrow().equals(original.admission(path))) throw sessionRunActive();
                        retained = true;
                    }
                }
                for (Path path : paths) {
                    Path lock = ProductWorkspaceOccupancy.lockPath(authority, path);
                    var prior = ProductWorkspaceOccupancy.read(lock);
                    leases.add(acquireExact(lock, true, prior.map(ProductWorkspaceOccupancy.Admission::occurrence)).orElseThrow());
                }
                index.retainAll(paths);
                return new ManagedGroup(authority, original, List.copyOf(leases), retained);
            });
        } catch (IOException | RuntimeException | Error failure) {
            closeGroup(leases, failure);
            if (failure instanceof IOException io) throw new IllegalStateException("workspace.operation-acquisition-uncertain", io);
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw (Error) failure;
        }
    }

    /** Closing OS leases never removes retained occupancy or proves that an unknown writer has settled. */
    static final class ManagedGroup implements AutoCloseable {
        private final Path authority;
        private final WorkspaceOperationIdentity original;
        private final List<RunLease> leases;
        private final boolean retainedOnEntry;
        private boolean closed;
        private ManagedGroup(Path authority, WorkspaceOperationIdentity original,
                List<RunLease> leases, boolean retainedOnEntry) {
            this.authority = authority; this.original = original; this.leases = leases; this.retainedOnEntry = retainedOnEntry;
        }
        boolean retainedOnEntry() { return retainedOnEntry; }
        void requireHeld() {
            if (closed) throw new IllegalStateException("workspace.original-W-unavailable");
            leases.forEach(RunLease::requireHeld);
            for (Path path : original.requiredWorkspaces()) {
                try { if (!path.toRealPath().equals(path)) throw new IllegalStateException("workspace.registered-path-changed"); }
                catch (IOException missing) { throw new IllegalStateException("workspace.registered-path-unavailable", missing); }
            }
        }
        void retain() throws IOException {
            requireHeld();
            OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"), "Workspace inventory lock", () -> {
                for (int i = 0; i < leases.size(); i++) leases.get(i).retainAdmission(original.admission(original.requiredWorkspaces().get(i)));
                return null;
            });
        }
        void releaseCompleted(io.github.ohyusu.longo.code.workspace.PatchJournal.PreparedObservation observed) throws IOException {
            requireHeld();
            if (!observed.occurrenceDigest().equals(original.occurrenceDigest()) || !observed.preparedCallRef().equals(original.preparedRef())
                    || !observed.writerSettled() || !observed.matchesAfter()
                    || observed.outcome() != io.github.ohyusu.longo.code.workspace.PatchJournal.PreparedOutcome.COMPLETED)
                throw new IllegalStateException("workspace.original-writer-unconfirmed");
            releaseOriginal();
        }
        void releaseSettled(io.github.ohyusu.longo.code.execution.CommandSettlement.PreparedObservation observed) throws IOException {
            requireHeld();
            // Code command evidence uses bare SHA-256; the Product admission uses its tagged form.
            if (!("sha256:" + observed.occurrenceDigest()).equals(original.occurrenceDigest())
                    || !observed.preparedCallRef().equals(original.preparedRef())
                    || !observed.checkpointState().equals("FINISHED") || !observed.writerSettled())
                throw new IllegalStateException("workspace.original-command-writer-unconfirmed");
            releaseOriginal();
        }
        private void releaseOriginal() throws IOException {
            OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"), "Workspace inventory lock", () -> {
                for (int i = 0; i < leases.size(); i++) {
                    Path lock = ProductWorkspaceOccupancy.lockPath(authority, original.requiredWorkspaces().get(i));
                    var prior = ProductWorkspaceOccupancy.read(lock);
                    if (prior.isPresent()) {
                        if (!prior.orElseThrow().equals(original.admission(original.requiredWorkspaces().get(i)))) throw sessionRunActive();
                        leases.get(i).releaseAdmission(original.occurrence());
                    }
                }
                return null;
            });
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            Throwable failure = closeGroup(leases, null);
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
        }
    }

    private static Throwable closeGroup(List<RunLease> leases, Throwable primary) {
        for (int i = leases.size() - 1; i >= 0; i--) {
            var lease = leases.get(i);
            try { lease.close(); }
            catch (RuntimeException | Error failure) {
                if (!lease.isReleased()) FAILED_ACQUISITIONS.add(lease);
                if (primary == null) primary = failure;
                else if (primary != failure) primary.addSuppressed(failure);
            }
        }
        return primary;
    }

    private static Optional<RunLease> acquireExact(Path path, boolean required,
            Optional<UUID> occurrence) {
        return acquireExact(path, required, occurrence, Optional.empty());
    }

    private static Optional<RunLease> acquireExact(Path path, boolean required,
            Optional<UUID> occurrence, Optional<WorkspaceResourceGroup.Identity> resourceOwner) {
        if (!JVM_WORKSPACE_RUNS.add(path)) {
            return unavailableRunLease(required);
        }
        FileChannel channel = null;
        FileLock lock = null;
        try {
            channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw failure("session.workspace-run-lock-invalid",
                        "Workspace run lock must be a regular file");
            }
            lock = channel.tryLock();
            if (lock == null || !lock.isValid()) {
                closeLeaseResources(lock, channel);
                JVM_WORKSPACE_RUNS.remove(path);
                return unavailableRunLease(required);
            }
            var resource = WorkspaceResourceGroup.readClaim(path);
            if (resource.isPresent() && (resourceOwner.isEmpty() || !resource.orElseThrow().group().equals(resourceOwner.orElseThrow()))) {
                closeLeaseResources(lock, channel); JVM_WORKSPACE_RUNS.remove(path); return unavailableRunLease(required);
            }
            Optional<ProductWorkspaceOccupancy.Admission> admission = ProductWorkspaceOccupancy.read(path);
            if (admission
                .map(value -> !occurrence.equals(Optional.of(value.occurrence())))
                .orElse(occurrence.isPresent())) {
                closeLeaseResources(lock, channel);
                JVM_WORKSPACE_RUNS.remove(path);
                return unavailableRunLease(required);
            }
            return Optional.of(new RunLease(path, channel, lock));
        } catch (OverlappingFileLockException overlap) {
            WorkspaceOccupancyIndex.retainUnknownLocalOwner(path, channel);
            JVM_WORKSPACE_RUNS.remove(path);
            return unavailableRunLease(required);
        } catch (IOException failure) {
            closeLeaseResources(lock, channel);
            JVM_WORKSPACE_RUNS.remove(path);
            throw failure("session.workspace-run-lock-failed",
                    "Could not acquire the workspace run lock", failure);
        } catch (RuntimeException | Error failure) {
            closeLeaseResources(lock, channel);
            JVM_WORKSPACE_RUNS.remove(path);
            throw failure;
        }
    }

    private static Optional<RunLease> unavailableRunLease(boolean required) {
        if (required) {
            throw sessionRunActive();
        }
        return Optional.empty();
    }

    static IllegalStateException sessionRunActive() {
        return new IllegalStateException("Another Longo task is active in this workspace");
    }

    private static void closeLeaseResources(FileLock lock, FileChannel channel) {
        if (lock != null) {
            try {
                lock.release();
            } catch (IOException ignored) {
                // The channel close below is the final OS-level release path.
            }
        }
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Acquisition failed; there is no product task to report to.
            }
        }
    }

    public static final class RunLease implements AutoCloseable {
        private final Path path;
        private final FileChannel channel;
        private final FileLock lock;
        private boolean closed;
        private boolean releaseConfirmed;
        private boolean fenceReleased;
        private IOException channelCloseFailure;
        private ProductWorkspaceOccupancy.OciExecution retainedOciExecution;

        RunLease(Path path, FileChannel channel, FileLock lock) {
            this.path = path;
            this.channel = channel;
            this.lock = lock;
        }

        /**
         * Atomically retains frozen admission before any Process or external dispatch.
         */
        public synchronized void retainAdmission(ProductWorkspaceOccupancy.Admission admission) {
            requireHeld();
            try {
                ProductWorkspaceOccupancy.retain(path, admission);
            } catch (IOException failure) {
                throw failure("session.workspace-admission-uncertain", "Workspace admission publication is uncertain",
                        failure);
            }
        }

        /**
         * Caller must prove terminal publication and execution-domain settlement first.
         */
        public synchronized void releaseAdmission(UUID occurrence) {
            requireHeld();
            try {
                ProductWorkspaceOccupancy.release(path, occurrence);
            } catch (IOException failure) {
                throw failure("session.workspace-admission-release-uncertain",
                        "Workspace admission release is uncertain", failure);
            }
        }

        /**
         * Retains the recovery location before ordinary OCI setup can dispatch.
         */
        public synchronized void retainOciExecution(Path workspace, Path runtimeExecutable, Path artifactDirectory) {
            requireHeld();
            try {
                ProductWorkspaceOccupancy.OciExecution execution = new ProductWorkspaceOccupancy.OciExecution(1,
                        workspace.toRealPath(), runtimeExecutable.toAbsolutePath().normalize(),
                        artifactDirectory.toRealPath());
                ProductWorkspaceOccupancy.retainOciExecution(path, execution);
                retainedOciExecution = execution;
            } catch (IOException failure) {
                throw failure("session.workspace-execution-uncertain",
                        "OCI workspace execution publication is uncertain", failure);
            }
        }

        /**
         * Clears only this lease's exact fact after its registered domains have settled.
         */
        public synchronized void releaseSettledOciExecution() {
            if (retainedOciExecution == null) {
                return;
            }
            requireHeld();
            try {
                ProductWorkspaceOccupancy.releaseSettledOciExecution(path, retainedOciExecution);
                retainedOciExecution = null;
            } catch (IOException failure) {
                throw failure("session.workspace-execution-release-uncertain",
                        "OCI workspace execution settlement is unconfirmed", failure);
            }
        }

        synchronized void reconcileOciExecution() {
            requireHeld();
            try {
                ProductWorkspaceOccupancy.reconcileOciExecution(path);
            } catch (IOException failure) {
                throw failure("session.workspace-execution-recovery-uncertain",
                        "Prior OCI workspace execution could not be reconciled", failure);
            }
        }

        synchronized void requireHeld() {
            if (closed || releaseConfirmed || !lock.isValid()) {
                throw new IllegalStateException("Workspace admission requires its active OS lease");
            }
        }

        /** Proves that this still-active OS lease covers the original canonical workspace. */
        public synchronized void requireHeld(Path workspace) {
            requireHeld();
            try {
                Path exact = OwnerPrivateStateFiles.prospectiveRealPath(Objects.requireNonNull(workspace, "workspace"));
                if (!exact.equals(workspace)
                        || !ProductWorkspaceOccupancy.lockPath(path.getParent(), exact).equals(path)) {
                    throw new IllegalStateException("Workspace operation requires its original workspace lease");
                }
            } catch (IOException failure) {
                throw failure("session.workspace-lease-binding-changed",
                        "Could not verify the original workspace lease", failure);
            }
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            IOException failure = null;
            try {
                if (!releaseConfirmed) {
                    if (lock.isValid()) {
                        lock.release();
                    }
                    releaseConfirmed = true;
                }
            } catch (IOException releaseFailure) {
                failure = releaseFailure;
            }
            if (channelCloseFailure == null) {
                try {
                    channel.close();
                    // FileLock's contract invalidates locks when their owning
                    // channel closes successfully, even if release() failed.
                    releaseConfirmed = true;
                    closed = true;
                } catch (IOException closeFailure) {
                    channelCloseFailure = closeFailure;
                }
            }
            // A failed close may already make isOpen() false. Retrying that
            // idempotent no-op is not new evidence that OS resources were freed.
            if (channelCloseFailure != null) {
                if (failure == null) {
                    failure = channelCloseFailure;
                } else if (failure != channelCloseFailure) {
                    failure.addSuppressed(channelCloseFailure);
                }
            }
            if (releaseConfirmed && !fenceReleased) {
                fenceReleased = true;
                JVM_WORKSPACE_RUNS.remove(path);
            }
            if (failure != null) {
                throw failure("session.workspace-run-release-failed",
                        "Could not completely release the workspace run lease", failure);
            }
        }

        /**
         * Whether positive lock-release or channel-close evidence permits workspace reuse.
         */
        public synchronized boolean isReleased() {
            return releaseConfirmed;
        }
    }
}
