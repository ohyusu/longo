package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.task.CodeSessionAuthority;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Original S1 RPC routing. RPC ids are correlation only; the authority owns command key retention and reads. */
final class SessionAuthorityProtocol {
    private static final Set<String> METHODS = Set.of("session/authority", "session/creationScope", "session/create",
            "session/submit", "session/creationCommand", "session/creationReceipt", "session/command", "session/workspaceReadiness", "session/snapshot", "turn/read", "turn/modelProgress",
            "turn/cancel", "turn/pause", "turn/resume", "turn/pauseState", "turn/outputs", "session/content", "interaction/read", "interaction/respond", "interaction/preparedView",
            "session/workspaceReview", "session/deliveryPreview", "session/deliveryCommit", "session/deliveryReconcile");
    private final Optional<CodeSessionAuthority> authority;
    SessionAuthorityProtocol(Optional<CodeSessionAuthority> authority) { this.authority = authority; }
    static boolean handles(String method) { return METHODS.contains(method); }
    boolean configured() { return authority.isPresent(); }

    private static <T> T params(ProtocolJson.Request request, Class<T> type) {
        for (var component : type.getRecordComponents()) {
            var value = request.params().get(component.getName());
            if (value == null || component.getType() == String.class && !value.isString()
                    || component.getType() == boolean.class && !value.isBoolean()
                    || component.getType() == Map.class && !value.isObject()
                    || component.getType() == int.class && (!value.isIntegralNumber() || !value.canConvertToInt()))
                throw new IllegalArgumentException("Original Session parameter token type mismatch");
        }
        return ProtocolJson.params(request, type);
    }

    CompletionStage<byte[]> dispatch(ProtocolJson.Request request) {
        if (request.method().equals("session/authority")) {
            params(request, AppSessionProtocol.SessionAuthorityParams.class);
            return CompletableFuture.completedFuture(ProtocolJson.result(request.id(), authority.map(CodeSessionAuthority::information)
                    .orElseGet(() -> new AppSessionProtocol.SessionAuthorityInfo(false, "UNAVAILABLE", "", Map.of()))));
        }
        CodeSessionAuthority target = authority.orElseThrow(() -> new IllegalStateException("Original Session authority is not configured"));
        CompletionStage<?> response = switch (request.method()) {
            case "session/creationScope" -> { params(request, AppSessionProtocol.SessionAuthorityParams.class); yield target.creationScope(); }
            case "session/create" -> target.create(params(request, AppSessionProtocol.SessionCreateParams.class));
            case "session/submit" -> target.submit(params(request, AppSessionProtocol.SessionSubmitParams.class));
            case "turn/cancel" -> target.cancel(params(request, AppSessionProtocol.TurnCancelParams.class));
            case "turn/pause" -> target.pause(params(request, AppSessionProtocol.TurnPauseParams.class));
            case "turn/resume" -> target.resume(params(request, AppSessionProtocol.TurnResumeParams.class));
            case "turn/pauseState" -> target.pauseState(params(request, AppSessionProtocol.TurnTargetParams.class));
            case "interaction/respond" -> target.respond(params(request, AppSessionProtocol.InteractionRespondParams.class));
            case "session/creationCommand" -> target.creationCommand(params(request, AppSessionProtocol.SessionCreationLookupParams.class));
            case "session/creationReceipt" -> target.creationReceipt(params(request, AppSessionProtocol.SessionTargetParams.class));
            case "session/command" -> target.command(params(request, AppSessionProtocol.SessionCommandLookupParams.class));
            case "session/workspaceReadiness" -> target.workspaceReadiness(params(request, AppSessionProtocol.SessionTargetParams.class));
            case "session/workspaceReview" -> target.workspaceReview(params(request, AppSessionProtocol.SessionTargetParams.class));
            case "session/deliveryPreview" -> target.deliveryPreview(params(request, AppSessionProtocol.SessionDeliveryPreviewParams.class));
            case "session/deliveryCommit" -> target.deliveryCommit(params(request, AppSessionProtocol.SessionDeliveryCommitParams.class));
            case "session/deliveryReconcile" -> target.deliveryReconcile(params(request, AppSessionProtocol.SessionDeliveryCommitParams.class));
            case "session/snapshot" -> target.snapshot(params(request, AppSessionProtocol.SessionTargetParams.class));
            case "turn/read" -> target.turn(params(request, AppSessionProtocol.TurnTargetParams.class));
            case "turn/modelProgress" -> target.modelProgress(params(request, AppSessionProtocol.TurnTargetParams.class));
            case "interaction/read" -> target.interaction(params(request, AppSessionProtocol.InteractionTargetParams.class));
            case "interaction/preparedView" -> target.preparedView(params(request, AppSessionProtocol.InteractionPreparedViewParams.class));
            case "turn/outputs" -> target.outputs(params(request, AppSessionProtocol.SessionOutputsParams.class));
            case "session/content" -> target.content(params(request, AppSessionProtocol.SessionContentParams.class));
            default -> throw new IllegalArgumentException("Unknown Session method");
        };
        // Cancellation of this transport-owned encoding view never cancels the authority's original stage.
        return response.thenApply(value -> ProtocolJson.result(request.id(), value));
    }
}
