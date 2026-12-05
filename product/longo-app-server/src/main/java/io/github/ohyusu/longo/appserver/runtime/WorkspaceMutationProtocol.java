package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.store.GitDeliveryService;
import io.github.ohyusu.longo.appserver.store.WorkspaceChangeRevertService;
import io.github.ohyusu.longo.appserver.task.CodeWorkspaceAccess;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Objects;
import java.util.Optional;

/**
 * Translates Product-owned workspace mutation requests and validates returned identities.
 */
final class WorkspaceMutationProtocol {
    private final CodeWorkspaceAccess host;
    private final boolean managedWorktrees;
    private final Optional<GitDeliveryService> gitDelivery;
    private final Optional<WorkspaceChangeRevertService> workspaceRevert;

    WorkspaceMutationProtocol(CodeWorkspaceAccess host, boolean managedWorktrees, Optional<GitDeliveryService> gitDelivery,
            Optional<WorkspaceChangeRevertService> workspaceRevert) {
        this.host = Objects.requireNonNull(host, "host");
        this.managedWorktrees = managedWorktrees;
        this.gitDelivery = Objects.requireNonNull(gitDelivery, "gitDelivery");
        this.workspaceRevert = Objects.requireNonNull(workspaceRevert, "workspaceRevert");
    }

    boolean gitDeliveryAvailable() {
        return gitDelivery.isPresent();
    }

    boolean workspaceRevertAvailable() {
        return workspaceRevert.isPresent();
    }

    byte[] handle(ProtocolJson.Request request) {
        Object result = switch (request.method()) {
            case "delivery/git/preview" -> previewGit(request);
            case "delivery/git/commit" -> mutateGit(request, false);
            case "delivery/git/reconcile" -> mutateGit(request, true);
            case "delivery/git/push/preview" -> previewPush(request);
            case "delivery/git/push" -> mutatePush(request, false);
            case "delivery/git/push/reconcile" -> mutatePush(request, true);
            case "delivery/git/pull-request/preview" -> previewPullRequest(request);
            case "delivery/git/pull-request/create" -> mutatePullRequest(request, false);
            case "delivery/git/pull-request/reconcile" -> mutatePullRequest(request, true);
            case "workspace/revert/preview" -> previewRevert(request);
            case "workspace/revert/apply" -> mutateRevert(request, false);
            case "workspace/revert/reconcile" -> mutateRevert(request, true);
            case "workspace/worktree/create" -> createWorktree(request);
            default -> throw new IllegalArgumentException("Unsupported workspace mutation method: " + request.method());
        };
        return ProtocolJson.result(request.id(), result);
    }

    private AppProtocol.GitDeliveryPreviewResult previewGit(ProtocolJson.Request request) {
        AppProtocol.GitDeliveryPreviewParams params =
                ProtocolJson.params(request, AppProtocol.GitDeliveryPreviewParams.class);
        AppProtocol.GitDeliveryPreviewResult result =
                Objects.requireNonNull(gitService(request).preview(params), "GitDeliveryService returned null preview");
        if (!result.sessionId().equals(params.sessionId()) || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("GitDeliveryService returned mismatched preview identity");
        }
        return result;
    }

    private AppProtocol.GitDeliveryCommitResult mutateGit(ProtocolJson.Request request, boolean reconcile) {
        AppProtocol.GitDeliveryCommitParams params =
                ProtocolJson.params(request, AppProtocol.GitDeliveryCommitParams.class);
        GitDeliveryService service = gitService(request);
        AppProtocol.GitDeliveryCommitResult result = Objects.requireNonNull(reconcile
                ? service.reconcile(params)
                : service.commit(params), "GitDeliveryService returned null result");
        if (!result.operationId().equals(params.operationId()) || !result.sessionId().equals(params.sessionId())
                || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("GitDeliveryService returned mismatched commit identity");
        }
        return result;
    }

    private AppProtocol.GitPushPreviewResult previewPush(ProtocolJson.Request request) {
        AppProtocol.GitPushPreviewParams params = ProtocolJson.params(request, AppProtocol.GitPushPreviewParams.class);
        AppProtocol.GitPushPreviewResult result = Objects.requireNonNull(gitService(request).previewPush(params),
                "GitDeliveryService returned null Push preview");
        if (!result.sessionId().equals(params.sessionId()) || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("GitDeliveryService returned mismatched Push preview identity");
        }
        return result;
    }

    private AppProtocol.GitPushResult mutatePush(ProtocolJson.Request request, boolean reconcile) {
        AppProtocol.GitPushParams params = ProtocolJson.params(request, AppProtocol.GitPushParams.class);
        GitDeliveryService service = gitService(request);
        AppProtocol.GitPushResult result = Objects.requireNonNull(reconcile
                ? service.reconcilePush(params)
                : service.push(params), "GitDeliveryService returned null Push result");
        if (!result.operationId().equals(params.operationId()) || !result.sessionId().equals(params.sessionId())
                || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("GitDeliveryService returned mismatched Push identity");
        }
        return result;
    }

    private AppProtocol.GitPullRequestPreviewResult previewPullRequest(ProtocolJson.Request request) {
        AppProtocol.GitPullRequestPreviewParams params =
                ProtocolJson.params(request, AppProtocol.GitPullRequestPreviewParams.class);
        AppProtocol.GitPullRequestPreviewResult result = Objects.requireNonNull(gitService(request)
                    .previewPullRequest(params), "GitDeliveryService returned null pull-request preview");
        if (!result.sessionId().equals(params.sessionId()) || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("GitDeliveryService returned mismatched pull-request preview identity");
        }
        return result;
    }

    private AppProtocol.GitPullRequestResult mutatePullRequest(ProtocolJson.Request request, boolean reconcile) {
        AppProtocol.GitPullRequestParams params = ProtocolJson.params(request, AppProtocol.GitPullRequestParams.class);
        GitDeliveryService service = gitService(request);
        AppProtocol.GitPullRequestResult result = Objects.requireNonNull(reconcile
                ? service.reconcilePullRequest(params)
                : service.createPullRequest(params), "GitDeliveryService returned null pull-request result");
        if (!result.operationId().equals(params.operationId()) || !result.sessionId().equals(params.sessionId())
                || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("GitDeliveryService returned mismatched pull-request identity");
        }
        return result;
    }

    private AppProtocol.WorkspaceRevertPreviewResult previewRevert(ProtocolJson.Request request) {
        AppProtocol.WorkspaceRevertPreviewParams params =
                ProtocolJson.params(request, AppProtocol.WorkspaceRevertPreviewParams.class);
        AppProtocol.WorkspaceRevertPreviewResult result = Objects.requireNonNull(revertService(request).preview(params),
                "WorkspaceChangeRevertService returned null preview");
        if (!result.sessionId().equals(params.sessionId()) || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("WorkspaceChangeRevertService returned mismatched preview identity");
        }
        return result;
    }

    private AppProtocol.WorkspaceRevertResult mutateRevert(ProtocolJson.Request request, boolean reconcile) {
        AppProtocol.WorkspaceRevertParams params = ProtocolJson.params(request, AppProtocol.WorkspaceRevertParams.class);
        WorkspaceChangeRevertService service = revertService(request);
        AppProtocol.WorkspaceRevertResult result = Objects.requireNonNull(reconcile
                ? service.reconcile(params)
                : service.apply(params), "WorkspaceChangeRevertService returned null result");
        if (!result.operationId().equals(params.operationId()) || !result.sessionId().equals(params.sessionId())
                || !result.runId().equals(params.runId())) {
            throw new IllegalStateException("WorkspaceChangeRevertService returned mismatched mutation identity");
        }
        return result;
    }

    private AppProtocol.ManagedWorktreeCreateResult createWorktree(ProtocolJson.Request request) {
        if (!managedWorktrees) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise managed worktrees");
        }
        AppProtocol.ManagedWorktreeCreateParams params =
                ProtocolJson.params(request, AppProtocol.ManagedWorktreeCreateParams.class);
        try {
            AppProtocol.ManagedWorktreeCreateResult result = host
                .createManagedWorktree(SessionId.of(params.sessionId()))
                .orElseThrow(() -> new IllegalStateException(
                        "The host advertised managed worktrees without a worktree service"));
            if (!result.sessionId().equals(params.sessionId())) {
                throw new IllegalStateException("CodeProductHost returned a worktree for another task");
            }
            return result;
        } catch (IllegalArgumentException invalid) {
            throw failure(request, -32602, AppProtocol.AppErrorReason.INVALID_PARAMS, invalid.getMessage());
        } catch (IllegalStateException invalidState) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE, invalidState.getMessage());
        }
    }

    private GitDeliveryService gitService(ProtocolJson.Request request) {
        return gitDelivery.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not provide Product-owned Git delivery"));
    }

    private WorkspaceChangeRevertService revertService(ProtocolJson.Request request) {
        return workspaceRevert.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not provide Product-owned workspace restoration"));
    }

    private static ProtocolJson.ProtocolFailure failure(ProtocolJson.Request request, int rpcCode,
            AppProtocol.AppErrorReason reason, String message) {
        return new ProtocolJson.ProtocolFailure(rpcCode, reason, message, request.id());
    }
}
