package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.util.concurrent.CompletionStage;

/** Closed Product transport face of one already configured Session authority. It creates no execution owner. */
public interface CodeSessionAuthority {
    AppSessionProtocol.SessionAuthorityInfo information();
    CompletionStage<AppSessionProtocol.SessionReadResult> creationScope();
    CompletionStage<AppSessionProtocol.SessionCommandResult> create(AppSessionProtocol.SessionCreateParams request);
    CompletionStage<AppSessionProtocol.SessionCommandResult> submit(AppSessionProtocol.SessionSubmitParams request);
    CompletionStage<AppSessionProtocol.SessionCommandResult> cancel(AppSessionProtocol.TurnCancelParams request);
    CompletionStage<AppSessionProtocol.SessionCommandResult> pause(AppSessionProtocol.TurnPauseParams request);
    CompletionStage<AppSessionProtocol.SessionCommandResult> resume(AppSessionProtocol.TurnResumeParams request);
    CompletionStage<AppSessionProtocol.SessionReadResult> pauseState(AppSessionProtocol.TurnTargetParams request);
    CompletionStage<AppSessionProtocol.SessionCommandResult> respond(AppSessionProtocol.InteractionRespondParams request);
    CompletionStage<AppSessionProtocol.SessionReadResult> creationCommand(AppSessionProtocol.SessionCreationLookupParams request);
    /** Reads the original creation receipt through its authority, using the retained target locator. */
    CompletionStage<AppSessionProtocol.SessionReadResult> creationReceipt(AppSessionProtocol.SessionTargetParams request);
    CompletionStage<AppSessionProtocol.SessionReadResult> command(AppSessionProtocol.SessionCommandLookupParams request);
    CompletionStage<AppSessionProtocol.SessionWorkspaceReadinessResult> workspaceReadiness(AppSessionProtocol.SessionTargetParams request);
    CompletionStage<AppSessionProtocol.SessionReadResult> snapshot(AppSessionProtocol.SessionTargetParams request);
    CompletionStage<AppSessionProtocol.SessionReadResult> turn(AppSessionProtocol.TurnTargetParams request);
    /** Optional transient display observation; it never authorizes or completes work. */
    default CompletionStage<AppSessionProtocol.SessionReadResult> modelProgress(AppSessionProtocol.TurnTargetParams request) {
        return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException("Session model progress unavailable"));
    }
    CompletionStage<AppSessionProtocol.SessionReadResult> interaction(AppSessionProtocol.InteractionTargetParams request);
    CompletionStage<AppSessionProtocol.SessionReadResult> preparedView(AppSessionProtocol.InteractionPreparedViewParams params);
    CompletionStage<AppSessionProtocol.SessionReadResult> outputs(AppSessionProtocol.SessionOutputsParams request);
    CompletionStage<AppSessionProtocol.SessionReadResult> content(AppSessionProtocol.SessionContentParams request);
    default CompletionStage<AppSessionProtocol.SessionWorkspaceReviewResult> workspaceReview(AppSessionProtocol.SessionTargetParams request) { return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException("Session workspace review unavailable")); }
    default CompletionStage<AppSessionProtocol.SessionDeliveryPreviewResult> deliveryPreview(AppSessionProtocol.SessionDeliveryPreviewParams request) { return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException("Session delivery unavailable")); }
    default CompletionStage<AppSessionProtocol.SessionDeliveryCommitResult> deliveryCommit(AppSessionProtocol.SessionDeliveryCommitParams request) { return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException("Session delivery unavailable")); }
    default CompletionStage<AppSessionProtocol.SessionDeliveryCommitResult> deliveryReconcile(AppSessionProtocol.SessionDeliveryCommitParams request) { return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException("Session delivery unavailable")); }
}
