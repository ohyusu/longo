package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.task.CodeWorkspaceAccess;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Read-only file requests; lifecycle and capability admission remain in AppServerRuntime.
 */
final class WorkspaceFilePreviewRequests {
    private WorkspaceFilePreviewRequests() {
    }

    static AppProtocol.WorkspaceFilePreviewResult handle(ProtocolJson.Request request, CodeWorkspaceAccess host) {
        boolean explicitPath = request.method().equals("workspace/file/open");
        AppProtocol.WorkspaceFilePreviewParams binding =
                explicitPath ? null : ProtocolJson.params(request, AppProtocol.WorkspaceFilePreviewParams.class);
        AppProtocol.WorkspaceFileOpenParams params = explicitPath
                ? ProtocolJson.params(request, AppProtocol.WorkspaceFileOpenParams.class)
                : new AppProtocol.WorkspaceFileOpenParams(binding.sessionId(), binding.path(), binding.startLine(),
                        binding.maxLines(), binding.maxBytes());
        AppProtocol.WorkspaceFilePreviewResult result = Objects.requireNonNull(explicitPath
                ? host.openWorkspaceFile(params)
                : host.previewWorkspaceFile(binding), "CodeProductHost returned null workspace file preview");
        if ((binding != null
                && (!result.referenceId().equals(binding.referenceId()) || !result.path().equals(binding.path())))
                || !result.referenceId().matches("workspace-ref:[a-f0-9]{64}")
                || result.startLine() != Math.min((long) params.startLine(), (long) result.totalLines() + 1)
                || result.content().getBytes(StandardCharsets.UTF_8).length > params.maxBytes()
                || result.endLine() - result.startLine() + 1 > params.maxLines()) {
            throw new IllegalStateException("CodeProductHost returned mismatched workspace file preview");
        }
        return result;
    }
}
