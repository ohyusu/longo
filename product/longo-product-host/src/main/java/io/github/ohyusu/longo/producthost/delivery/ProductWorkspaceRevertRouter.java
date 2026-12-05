package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.WorkspaceChangeRevertService;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Routes exact workspace restoration to the Session's persisted checkout.
 */
public final class ProductWorkspaceRevertRouter implements WorkspaceChangeRevertService {
    private static final Set<WorkspaceRunLeases.RunLease> RETAINED_LEASES = ConcurrentHashMap.newKeySet();
    private final Function<SessionId, ProductExecutionEnvironment> environments;
    private final Path stateDirectory;
    private final ProductRunEvidenceStore evidenceStore;
    private final ProductDeliveryRecoveryStore recoveryStore;
    private final ProductSessionStore sessions;
    private final Map<Path, ProductWorkspaceRevertService> services = new ConcurrentHashMap<>();

    public ProductWorkspaceRevertRouter(Function<SessionId, ProductExecutionEnvironment> environments,
            Path stateDirectory, ProductRunEvidenceStore evidenceStore, ProductDeliveryRecoveryStore recoveryStore,
            ProductSessionStore sessions) {
        this.environments = Objects.requireNonNull(environments, "environments");
        this.stateDirectory = Objects.requireNonNull(stateDirectory, "stateDirectory");
        this.evidenceStore = Objects.requireNonNull(evidenceStore, "evidenceStore");
        this.recoveryStore = Objects.requireNonNull(recoveryStore, "recoveryStore");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    @Override
    public AppProtocol.WorkspaceRevertPreviewResult preview(AppProtocol.WorkspaceRevertPreviewParams params) {
        return withWorkspaceLease(params.sessionId(), workspace -> service(workspace).preview(params));
    }

    @Override
    public AppProtocol.WorkspaceRevertResult apply(AppProtocol.WorkspaceRevertParams params) {
        return withWorkspaceLease(params.sessionId(), workspace -> service(workspace).apply(params));
    }

    @Override
    public AppProtocol.WorkspaceRevertResult reconcile(AppProtocol.WorkspaceRevertParams params) {
        return withWorkspaceLease(params.sessionId(), workspace -> {
            AppProtocol.WorkspaceRevertResult result = service(workspace).reconcile(params);
            if (result.outcome() == AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED) {
                retireRecovery(params);
            }
            return result;
        });
    }

    /** Retires a receipt's leftover checkpoint only while its Run still owns the exact Session head. */
    private void retireRecovery(AppProtocol.WorkspaceRevertParams params) {
        try {
            SessionId sessionId = SessionId.of(params.sessionId());
            long headVersion = sessions.head(sessionId).toCompletableFuture().join().version();
            var latest = evidenceStore.latestBySession(Map.of(sessionId, headVersion)).get(sessionId);
            if (latest == null || latest.sessionVersion() != headVersion
                    || !latest.runId().value().equals(params.runId())) {
                return;
            }
            var pending = recoveryStore.read(sessionId);
            if (pending.isPresent()
                    && ProductWorkspaceRevertService.previewDigest(params.sessionId(), params.runId(),
                            pending.orElseThrow()).equals(params.previewDigest())) {
                recoveryStore.clearIfMatches(sessionId, pending.orElseThrow());
            }
        } catch (RuntimeException ignored) {
            // Cleanup cannot revoke the durable restoration receipt; explicit reconciliation can retry it.
        }
    }

    private <T> T withWorkspaceLease(String sessionId, Function<Path, T> operation) {
        Path workspace = environments.apply(SessionId.of(sessionId)).workspace();
        WorkspaceRunLeases.RunLease lease = WorkspaceRunLeases.acquireRunLease(workspace);
        RETAINED_LEASES.add(lease);
        Throwable failure = null;
        try {
            return operation.apply(workspace);
        } catch (RuntimeException | Error operationFailure) {
            failure = operationFailure;
            throw operationFailure;
        } finally {
            try {
                lease.close();
                RETAINED_LEASES.remove(lease);
            } catch (RuntimeException | Error closeFailure) {
                if (failure == null) {
                    throw closeFailure;
                }
                failure.addSuppressed(closeFailure);
            }
        }
    }

    public Set<ProductWorkspaceRevertService.RevertedRun> revertedRuns(
            Set<ProductWorkspaceRevertService.RevertedRun> candidates) {
        Set<ProductWorkspaceRevertService.RevertedRun> exact = Set.copyOf(candidates);
        LinkedHashSet<ProductWorkspaceRevertService.RevertedRun> reverted = new LinkedHashSet<>();
        for (ProductWorkspaceRevertService.RevertedRun candidate : exact) {
            if (service(candidate.sessionId()).revertedRuns(Set.of(candidate)).contains(candidate)) {
                reverted.add(candidate);
            }
        }
        return Set.copyOf(reverted);
    }

    private ProductWorkspaceRevertService service(SessionId sessionId) {
        return service(environments.apply(sessionId).workspace());
    }

    private ProductWorkspaceRevertService service(Path workspace) {
        return services.computeIfAbsent(workspace, path -> new ProductWorkspaceRevertService(path, stateDirectory,
                evidenceStore, recoveryStore));
    }
}
