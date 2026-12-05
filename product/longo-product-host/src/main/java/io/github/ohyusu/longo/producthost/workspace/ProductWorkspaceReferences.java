package io.github.ohyusu.longo.producthost.workspace;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Reuses catalogs by actual workspace while preserving draft and retained-task ownership.
 */
public final class ProductWorkspaceReferences {
    // Resource policy for reusable observations, not a Session or viewer concurrency limit.
    // Each retained catalog keeps at most two search snapshots; one-shot calls retain none here.
    private static final int MAX_RETAINED_WORKSPACE_CATALOGS = 2;
    private final Path root;
    private final Function<SessionId, Optional<ProductExecutionEnvironment>> environments;
    private final Map<Path, ProductWorkspaceReferenceCatalog> catalogs = new LinkedHashMap<>(4, 0.75f, true);

    public ProductWorkspaceReferences(Path root,
            Function<SessionId, Optional<ProductExecutionEnvironment>> environments) {
        this.root = root;
        this.environments = environments;
    }

    public ProductWorkspaceReferenceCatalog forDraft(String sessionId) {
        return catalog(sessionId, false);
    }

    public AppProtocol.WorkspaceFilePreviewResult open(AppProtocol.WorkspaceFileOpenParams params) {
        return catalog(params.sessionId(), true).open(params);
    }

    private ProductWorkspaceReferenceCatalog catalog(String sessionId, boolean requireRetainedTask) {
        Path workspace = root;
        if (sessionId != null && !sessionId.isEmpty()) {
            Optional<ProductExecutionEnvironment> environment = environments.apply(SessionId.of(sessionId));
            if (requireRetainedTask && environment.isEmpty()) {
                throw new IllegalArgumentException("The selected task is no longer available");
            }
            workspace = environment.map(ProductExecutionEnvironment::workspace).orElse(root);
        }
        synchronized (catalogs) {
            ProductWorkspaceReferenceCatalog catalog =
                    catalogs.computeIfAbsent(workspace, ProductWorkspaceReferenceCatalog::new);
            while (catalogs.size() > MAX_RETAINED_WORKSPACE_CATALOGS) {
                Map.Entry<Path, ProductWorkspaceReferenceCatalog> eldest = catalogs.entrySet().iterator().next();
                catalogs.remove(eldest.getKey());
                eldest.getValue().retireSearchSessions();
            }
            return catalog;
        }
    }
}
