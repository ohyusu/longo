package io.github.ohyusu.longo.appserver.store;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;

/**
 * Product-owned Git handoff boundary.
 *
 * <p>This is deliberately outside Agent Runtime, Harness and Tool execution.
 * Preview binds one retained verified coding result to an exact Git HEAD and
 * candidate tree. Commit is an explicit user Product action and reconciliation
 * resolves response-loss without allowing the model to own Git delivery.</p>
 */
public interface GitDeliveryService {
    /**
     * Builds one exact, bounded compare-and-set commit preview.
     */
    AppProtocol.GitDeliveryPreviewResult preview(AppProtocol.GitDeliveryPreviewParams params);

    /**
     * Commits one still-current preview under an idempotent operation identity.
     */
    AppProtocol.GitDeliveryCommitResult commit(AppProtocol.GitDeliveryCommitParams params);

    /**
     * Reconciles a possibly dispatched commit without retrying its mutation.
     */
    AppProtocol.GitDeliveryCommitResult reconcile(AppProtocol.GitDeliveryCommitParams params);

    /**
     * Discovers one exact non-force remote branch delivery.
     */
    default AppProtocol.GitPushPreviewResult previewPush(AppProtocol.GitPushPreviewParams params) {
        throw new IllegalStateException("Remote Git delivery is unavailable");
    }

    /**
     * Pushes one still-current exact commit without force.
     */
    default AppProtocol.GitPushResult push(AppProtocol.GitPushParams params) {
        throw new IllegalStateException("Remote Git delivery is unavailable");
    }

    /**
     * Reconciles a possibly dispatched Push without retrying it.
     */
    default AppProtocol.GitPushResult reconcilePush(AppProtocol.GitPushParams params) {
        throw new IllegalStateException("Remote Git delivery is unavailable");
    }

    /**
     * Discovers one exact hosted pull-request target after Push settlement.
     */
    default AppProtocol.GitPullRequestPreviewResult previewPullRequest(AppProtocol.GitPullRequestPreviewParams params) {
        throw new IllegalStateException("Hosted pull-request delivery is unavailable");
    }

    /**
     * Creates one still-current pull request through the Product Host's authenticated adapter.
     */
    default AppProtocol.GitPullRequestResult createPullRequest(AppProtocol.GitPullRequestParams params) {
        throw new IllegalStateException("Hosted pull-request delivery is unavailable");
    }

    /**
     * Reconciles a possibly dispatched pull-request creation without retrying it.
     */
    default AppProtocol.GitPullRequestResult reconcilePullRequest(AppProtocol.GitPullRequestParams params) {
        throw new IllegalStateException("Hosted pull-request delivery is unavailable");
    }
}
