package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded Product resource participant; native Session execution remains with the original Managed owner. */
final class ManagedWorkspacePreparation implements ProductSessionAssembly.CreationAccepted, AutoCloseable {
    private static final int CAPACITY = 32;
    private static final WorkspaceResourcePlan.MaterializationBudget BUDGET = new WorkspaceResourcePlan.MaterializationBudget(
            2L << 30, 8L << 30, 500_000, 64L << 20, 256L << 20, 128, 200_000, 30_000,
            256L << 20, new BigDecimal("0.05"), 1);
    private final ManagedProductConfiguration configuration;
    private final ProductResourceStore store;
    private final SessionAccess access;
    private final WorkspaceResourceExecution.CommandSetup commandSetup;
    private final Set<SessionRef> pending = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor worker;
    private final AtomicBoolean closed = new AtomicBoolean();
    private ProductSessionCatalog catalog;

    ManagedWorkspacePreparation(ManagedProductConfiguration configuration, ProductResourceStore store,
            SessionAccess access, Runnable afterClosed) {
        this.configuration = Objects.requireNonNull(configuration); this.store = Objects.requireNonNull(store);
        this.access = Objects.requireNonNull(access); Objects.requireNonNull(afterClosed);
        if (!store.storeId().equals(configuration.storeId())) throw new IllegalArgumentException("Managed original store differs");
        commandSetup = configuration.commandSetup(store).<WorkspaceResourceExecution.CommandSetup>map(value -> value)
                .orElse(WorkspaceResourceExecution.CommandSetup.NONE);
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(CAPACITY), task -> {
            var thread = new Thread(task, "cfa-managed-workspace-preparation"); thread.setDaemon(false); return thread;
        }, new ThreadPoolExecutor.AbortPolicy()) {
            @Override protected void terminated() { afterClosed.run(); }
        };
    }

    @Override public void accepted(CommandLookupRef lookup, SessionRef session, CommandReceipt.Kind kind) {
        if (catalog == null) throw new IllegalStateException("Managed resource recovery is not initialized");
        if (kind != CommandReceipt.Kind.CREATE_SESSION)
            throw new IllegalStateException("Managed fork resource borrowing is not yet configured");
        if (closed.get()) throw new IllegalStateException("Managed resource preparation closed");
        if (!pending.add(session)) return;
        try {
            worker.execute(() -> {
                try { if (!closed.get()) prepare(lookup, session); }
                catch (RuntimeException | IOException failure) {
                    // No arbitrary exception text, credential or path crosses this process diagnostic boundary.
                    System.err.println("longo-managed: original Workspace preparation is unavailable; retained identity preserved");
                } finally { pending.remove(session); }
            });
        } catch (RuntimeException rejected) { pending.remove(session); throw rejected; }
    }

    /** Replays only authenticated retained creation hints, never a new Session command. */
    void recover(ProductSessionAssembly assembly) throws IOException {
        if (catalog != null) throw new IllegalStateException("Managed resource recovery already initialized");
        catalog = new ProductSessionCatalog(assembly);
        Path directory = configuration.catalogDirectory().resolve("catalog-v10/session-projections");
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(directory)) throw new IllegalStateException("Managed projection directory changed");
        worker.execute(() -> recoverOriginals(directory));
    }

    private void recoverOriginals(Path directory) {
        // Stream old navigation hints with constant memory. The queue bound is not a lifetime history limit.
        try (var entries = Files.newDirectoryStream(directory, "*.json")) {
            for (Path path : entries) {
                if (closed.get()) return;
                try {
                    var n = WorkspaceResourceDocuments.read(ProductStoreLifecycle.read(path, 65_536), 65_536);
                    SessionRef session = SessionRef.of(WorkspaceResourceDocuments.string(n, "scope"),
                            WorkspaceResourceDocuments.string(n, "sessionId"));
                    if (!path.getFileName().toString().equals(ProductSessionIdentity.storageKey(session) + ".json"))
                        throw new IllegalStateException("Managed original projection path differs");
                    var original = catalog.requireCreationProjection(session);
                    var state = catalog.workspacePreparation(session);
                    if (state.isPresent() && state.orElseThrow() != ProductSessionCatalog.WorkspacePreparation.PREPARING) continue;
                    if (!pending.add(session)) continue;
                    try { prepare(original.lookup(), session); }
                    finally { pending.remove(session); }
                } catch (RuntimeException | IOException failure) {
                    System.err.println("longo-managed: retained Workspace recovery unavailable; original identity preserved");
                }
            }
        } catch (IOException unavailable) {
            System.err.println("longo-managed: retained Workspace projections unavailable");
        }
    }

    void requireSubmit(SessionRef session) {
        configuration.requireCurrentRegistration();
        var committed = new WorkspaceResourceCreation(access).recover(store, ProductSessionIdentity.alias(session))
                .toCompletableFuture().join();
        requirePlan(session, committed.plan());
    }

    private void prepare(CommandLookupRef lookup, SessionRef session) throws IOException {
        configuration.requireCurrentRegistration();
        var original = new WorkspaceResourceCreation(access).verify(lookup, session).toCompletableFuture().join();
        var projected = catalog.requireCreationProjection(session);
        if (!projected.lookup().equals(lookup) || !projected.receiptDigest().equals(original.receiptDigest()))
            throw new IllegalStateException("Managed original creation projection differs");
        if (original.kind() != CommandReceipt.Kind.CREATE_SESSION)
            throw new IllegalStateException("Managed fork requires its original borrowed resource");
        Path metadata = configuration.catalogDirectory().resolve("catalog-v10/sessions")
                .resolve(ProductSessionIdentity.storageKey(session)).resolve("metadata.json");
        WorkspaceResourcePreparation.CommittedResourcePlan committed;
        if (Files.exists(metadata, LinkOption.NOFOLLOW_LINKS)) {
            committed = store.readCommittedResourcePlan(ProductSessionIdentity.alias(session), original);
        } else {
            WorkspaceResourcePlan plan = retainedPlan(session);
            var launcher = launcher(plan);
            committed = new WorkspaceResourceAdmission(store, access, this::requirePlan, launcher)
                    .prepare(lookup, session, plan, "");
        }
        requirePlan(session, committed.plan());
        var execution = new WorkspaceResourceExecution(store, this::requirePlan, launcher(committed.plan()), commandSetup);
        var first = execution.advance(committed);
        if (first.outcome() == WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED) execution.advance(committed);
        // RETRY_SAME / RECONCILE / FAILED is retained for original recovery; this callback does not spin or replace it.
    }

    private WorkspaceResourcePlan retainedPlan(SessionRef session) throws IOException {
        Path path = configuration.catalogDirectory().resolve("catalog-v10/resource-requests")
                .resolve(ProductSessionIdentity.storageKey(session) + ".plan.json");
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return checkedPlan(session, path);
        var w = configuration.worker();
        var snapshot = GitResourceWorkerLauncher.inspectSource(w.jdkHome(), w.classpath(), w.homeDirectory(),
                configuration.workspaceRoot(), configuration.workspaceRoot(), BUDGET);
        String owner = ProductSessionIdentity.storageKey(session);
        Path target = configuration.catalogDirectory().getParent().resolve("managed-workspaces")
                .resolve(store.storeId().toString()).resolve(WorkspaceResourceDocuments.digest(
                        snapshot.repositoryRoot().toString().getBytes(StandardCharsets.UTF_8))).resolve(owner);
        var candidate = new WorkspaceResourcePlan(store.storeId(), 1, ProductSessionIdentity.alias(session), owner,
                UUID.randomUUID(), snapshot.repositoryRoot(), snapshot.gitCommonDirectory(), snapshot.workspaceRelative(),
                snapshot.baseBranch(), snapshot.baseCommit(), snapshot.dirty(), snapshot.capabilityDigest(), snapshot.checkoutPolicy(),
                target, target.resolve(".git"), target.resolve(snapshot.workspaceRelative()).normalize(),
                WorkspaceResourcePlan.TASK_REF, BUDGET, Instant.now().truncatedTo(ChronoUnit.MICROS));
        return store.withProductControl(() -> {
            configuration.requireCurrentRegistration();
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return checkedPlan(session, path);
            OwnerPrivateStateFiles.privateDirectory(path.getParent(), "Managed original resource plan");
            WorkspaceResourcePreparation.writeExact(path, WorkspaceResourceDocuments.plan(candidate));
            return candidate;
        });
    }

    private WorkspaceResourcePlan checkedPlan(SessionRef session, Path path) throws IOException {
        var plan = WorkspaceResourceDocuments.readPlan(ProductStoreLifecycle.read(path, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
        requirePlan(session, plan); return plan;
    }
    private void requirePlan(SessionRef session, WorkspaceResourcePlan plan) {
        configuration.requireCurrentRegistration();
        plan.requireLayout(configuration.catalogDirectory());
        if (!plan.storeId().equals(configuration.storeId()) || !plan.ownerSessionId().equals(ProductSessionIdentity.alias(session))
                || !plan.sourceRepositoryRoot().equals(configuration.workspaceRoot())
                || !plan.sourceGitCommonDirectory().equals(configuration.workspaceRoot().resolve(".git"))
                || !plan.sourceWorkspaceRelative().equals("."))
            throw new IllegalStateException("Managed resource is outside its exact local registration");
    }
    private GitResourceWorkerLauncher launcher(WorkspaceResourcePlan plan) throws IOException {
        var w = configuration.worker();
        return new GitResourceWorkerLauncher(w.jdkHome(), w.classpath(), w.homeDirectory(), configuration.catalogDirectory(), plan);
    }
    @Override public void close() { if (closed.compareAndSet(false, true)) worker.shutdown(); }
}
