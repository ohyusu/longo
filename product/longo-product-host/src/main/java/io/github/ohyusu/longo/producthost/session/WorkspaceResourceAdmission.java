package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.SessionAccess;
import io.github.ohyusu.longo.api.session.SessionRef;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Original Product resource admission composition; it allocates no Session, thread, worker or W authority. */
final class WorkspaceResourceAdmission {
    private final ProductResourceStore store;
    private final WorkspaceResourceCreation originalCreation;
    private final CurrentResourceAccess currentAccess;
    private final SourceInspection sourceInspection;

    WorkspaceResourceAdmission(ProductResourceStore store, SessionAccess trustedSessionAccess,
            CurrentResourceAccess currentAccess, SourceInspection sourceInspection) {
        this.store = Objects.requireNonNull(store, "store");
        this.originalCreation = new WorkspaceResourceCreation(trustedSessionAccess);
        this.currentAccess = Objects.requireNonNull(currentAccess, "currentAccess");
        this.sourceInspection = Objects.requireNonNull(sourceInspection, "sourceInspection");
    }

    WorkspaceResourcePreparation.CommittedResourcePlan prepare(CommandLookupRef originalLookup,
            SessionRef originalSession, WorkspaceResourcePlan originalPlan, String frozenModelSelector) {
        Objects.requireNonNull(originalLookup, "originalLookup");
        Objects.requireNonNull(originalSession, "originalSession");
        Objects.requireNonNull(originalPlan, "originalPlan");
        Objects.requireNonNull(frozenModelSelector, "frozenModelSelector");
        currentAccess.requirePreparation(originalSession, originalPlan);
        List<java.nio.file.Path> required = List.of(originalPlan.sourceRepositoryRoot(), originalPlan.sourceGitCommonDirectory(),
                originalPlan.sourceRepositoryRoot().resolve(originalPlan.sourceWorkspaceRelative()).normalize());
        try (var source = store.acquireSourcePreparation(originalPlan)) {
            source.requireHeld(required);
            sourceInspection.requireUnchanged(originalPlan);
            // The lookup is awaited inside the same native W group; its READ permission grants no resource action.
            WorkspaceResourceCreation.Verified verified;
            try {
                verified = originalCreation.verify(originalLookup, originalSession).toCompletableFuture()
                        .get(Math.min(originalPlan.materializationBudget().attemptDeadlineMillis(), 30_000), TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("session.resource-admission-interrupted", interrupted);
            } catch (ExecutionException | TimeoutException unavailable) {
                throw new IllegalStateException("session.original-creation-unconfirmed", unavailable);
            }
            currentAccess.requirePreparation(originalSession, originalPlan);
            source.requireHeld(required);
            sourceInspection.requireUnchanged(originalPlan);
            return store.publishPreparing(verified, originalPlan, frozenModelSelector);
        }
    }

    /** Borrowed authenticated resource decision, not authentication and not a durable permission token. */
    @FunctionalInterface
    interface CurrentResourceAccess {
        void requirePreparation(SessionRef session, WorkspaceResourcePlan plan);
        static CurrentResourceAccess deny() {
            return (session, plan) -> { throw new IllegalStateException("session.resource-forbidden"); };
        }
    }

    /** Bound to the fixed read-only inspector by trusted assembly; no arbitrary request callback is accepted. */
    @FunctionalInterface
    interface SourceInspection {
        void requireUnchanged(WorkspaceResourcePlan plan);
        static SourceInspection unavailable() {
            return plan -> { throw new IllegalStateException("session.source-inspection-unavailable"); };
        }
    }
}
