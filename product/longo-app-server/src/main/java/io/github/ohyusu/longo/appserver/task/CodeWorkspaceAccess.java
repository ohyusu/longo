package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Objects;
import java.util.Optional;

/**
 * Host-owned workspace navigation, file preview and managed worktree creation.
 */
public interface CodeWorkspaceAccess {
    /**
     * Creates one Host-managed linked worktree from the current repository HEAD
     * and binds it to a fresh Session identity. The returned workspace is an
     * inert navigation target; this Host never starts execution inside it.
     */
    default Optional<AppProtocol.ManagedWorktreeCreateResult> createManagedWorktree(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return Optional.empty();
    }

    /**
     * Searches the canonical workspace without granting the client filesystem
     * authority. Hosts must return the exact normalized query in the result.
     */
    default AppProtocol.WorkspaceReferenceSearchResult searchWorkspaceReferences(
            AppProtocol.WorkspaceReferenceSearchParams params) {
        throw new UnsupportedOperationException("This host does not support workspace reference search");
    }

    default AppProtocol.WorkspaceReferenceSearchResult searchWorkspaceReferences(
            AppProtocol.WorkspaceReferenceSearchSessionParams params) {
        throw new UnsupportedOperationException("This host does not support workspace reference search sessions");
    }

    default AppProtocol.WorkspaceReferenceSearchSessionStopResult stopWorkspaceReferenceSearch(
            AppProtocol.WorkspaceReferenceSearchSessionStopParams params) {
        throw new UnsupportedOperationException("This host does not support workspace reference search sessions");
    }

    /**
     * Reads one Java-authoritative UTF-8 workspace file preview window.
     */
    default AppProtocol.WorkspaceFilePreviewResult openWorkspaceFile(AppProtocol.WorkspaceFileOpenParams params) {
        throw new UnsupportedOperationException("Workspace file opening is not supported");
    }

    default AppProtocol.WorkspaceFilePreviewResult previewWorkspaceFile(AppProtocol.WorkspaceFilePreviewParams params) {
        throw new UnsupportedOperationException("This host does not support workspace file preview");
    }
}
