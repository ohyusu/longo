package io.github.ohyusu.longo.appserver.store;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;

/**
 * Product-owned compare-and-set restoration of one retained workspace change set.
 */
public interface WorkspaceChangeRevertService {
    AppProtocol.WorkspaceRevertPreviewResult preview(AppProtocol.WorkspaceRevertPreviewParams params);

    AppProtocol.WorkspaceRevertResult apply(AppProtocol.WorkspaceRevertParams params);

    AppProtocol.WorkspaceRevertResult reconcile(AppProtocol.WorkspaceRevertParams params);
}
