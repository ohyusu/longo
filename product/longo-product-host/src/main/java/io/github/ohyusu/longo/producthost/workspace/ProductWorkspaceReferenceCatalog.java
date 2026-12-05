package io.github.ohyusu.longo.producthost.workspace;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.code.workspace.WorkspaceReferenceService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * App Protocol adapter over the shared Code workspace-reference capability.
 */
public final class ProductWorkspaceReferenceCatalog {
    // A bounded reusable observation cache, independent of Session/Run concurrency.
    // Stop or eviction releases the snapshot; a later legal query can observe again.
    private static final int MAX_SEARCH_SESSIONS = 2;
    private final WorkspaceReferenceService workspace;
    private final LinkedHashMap<String, WorkspaceReferenceService.SearchSession> searchSessions =
            new LinkedHashMap<>(16, 0.75f, true);
    private boolean searchSessionsRetired;

    public ProductWorkspaceReferenceCatalog(Path configuredRoot) {
        try {
            workspace = WorkspaceReferenceService.open(Objects.requireNonNull(configuredRoot, "configuredRoot"));
        } catch (IOException failure) {
            throw new UncheckedIOException("Canonical workspace cannot be opened", failure);
        }
    }

    public AppProtocol.WorkspaceReferenceSearchResult search(AppProtocol.WorkspaceReferenceSearchParams params) {
        Objects.requireNonNull(params, "params");
        EnumSet<WorkspaceReferenceService.ReferenceKind> kinds =
                EnumSet.noneOf(WorkspaceReferenceService.ReferenceKind.class);
        params
            .kinds()
            .forEach(kind -> kinds.add(toCodeKind(kind)));
        try {
            WorkspaceReferenceService.SearchResult result =
                    workspace.search(new WorkspaceReferenceService.SearchRequest(params.query(), kinds, params.limit()));
            return new AppProtocol.WorkspaceReferenceSearchResult(result.query(),
                    AppProtocol.WorkspaceCoverage.valueOf(result.coverage().name()), result.knownMatches(),
                    result.truncated(), result.truncationReasons(),
                    result.candidates().stream().map(ProductWorkspaceReferenceCatalog::toProtocol).toList());
        } catch (IOException failure) {
            throw new UncheckedIOException("Workspace reference catalog could not be searched", failure);
        }
    }

    public AppProtocol.WorkspaceReferenceSearchResult search(AppProtocol.WorkspaceReferenceSearchSessionParams params) {
        Objects.requireNonNull(params, "params");
        synchronized (searchSessions) {
            // A caller may have borrowed this catalog before its Host cache evicted it.
            // Serve that query without reviving an unowned reusable snapshot.
            if (searchSessionsRetired) return search(params.search());
            WorkspaceReferenceService.SearchSession session = searchSessions.get(params.searchSessionId());
            if (session == null) {
                try {
                    session = workspace.openSearchSession();
                } catch (IOException failure) {
                    throw new UncheckedIOException("Workspace reference search session could not be opened", failure);
                }
                searchSessions.put(params.searchSessionId(), session);
                evictSearchSessions();
            }
            // Keep the original observation borrowed until search finishes. Stop and
            // Host retirement use this same lock, including outside the App Server lane.
            WorkspaceReferenceService.SearchRequest request = searchRequest(params.search());
            return toProtocol(session.search(request));
        }
    }

    public AppProtocol.WorkspaceReferenceSearchSessionStopResult stop(
            AppProtocol.WorkspaceReferenceSearchSessionStopParams params) {
        Objects.requireNonNull(params, "params");
        WorkspaceReferenceService.SearchSession removed;
        synchronized (searchSessions) {
            removed = searchSessions.remove(params.searchSessionId());
        }
        if (removed != null) {
            removed.close();
        }
        return new AppProtocol.WorkspaceReferenceSearchSessionStopResult(params.searchSessionId(), removed != null);
    }

    void retireSearchSessions() {
        synchronized (searchSessions) {
            searchSessionsRetired = true;
            searchSessions.values().forEach(WorkspaceReferenceService.SearchSession::close);
            searchSessions.clear();
        }
    }

    private void evictSearchSessions() {
        while (searchSessions.size() > MAX_SEARCH_SESSIONS) {
            Map.Entry<String, WorkspaceReferenceService.SearchSession> eldest =
                    searchSessions.entrySet().iterator().next();
            searchSessions.remove(eldest.getKey());
            eldest.getValue().close();
        }
    }

    private static WorkspaceReferenceService.SearchRequest searchRequest(
            AppProtocol.WorkspaceReferenceSearchParams params) {
        EnumSet<WorkspaceReferenceService.ReferenceKind> kinds =
                EnumSet.noneOf(WorkspaceReferenceService.ReferenceKind.class);
        params
            .kinds()
            .forEach(kind -> kinds.add(toCodeKind(kind)));
        return new WorkspaceReferenceService.SearchRequest(params.query(), kinds, params.limit());
    }

    private static AppProtocol.WorkspaceReferenceSearchResult toProtocol(WorkspaceReferenceService.SearchResult result) {
        return new AppProtocol.WorkspaceReferenceSearchResult(result.query(),
                AppProtocol.WorkspaceCoverage.valueOf(result.coverage().name()), result.knownMatches(),
                result.truncated(), result.truncationReasons(),
                result.candidates().stream().map(ProductWorkspaceReferenceCatalog::toProtocol).toList());
    }

    public ResolvedWorkspaceReference resolve(AppProtocol.WorkspaceReferenceKind kind, String untrustedPath,
            String untrustedIdentity) {
        try {
            return resolved(workspace.resolve(toCodeKind(kind), untrustedPath, untrustedIdentity));
        } catch (IOException failure) {
            throw new UncheckedIOException("Workspace reference changed during resolution", failure);
        }
    }

    public ResolvedWorkspaceReference resolvePath(AppProtocol.WorkspaceReferenceKind kind, String untrustedPath) {
        try {
            return resolved(workspace.resolvePath(toCodeKind(kind), untrustedPath));
        } catch (IOException failure) {
            throw new UncheckedIOException("Workspace reference changed during resolution", failure);
        }
    }

    public AppProtocol.WorkspaceFilePreviewResult preview(AppProtocol.WorkspaceFilePreviewParams params) {
        Objects.requireNonNull(params, "params");
        try {
            WorkspaceReferenceService.FilePreview preview = workspace.previewFile(params.path(), params.referenceId(),
                    params.startLine(), params.maxLines(), params.maxBytes());
            return new AppProtocol.WorkspaceFilePreviewResult(preview.id(), preview.path(), preview.sha256(),
                    preview.totalBytes(), preview.startLine(), preview.endLine(), preview.totalLines(),
                    preview.truncated(), preview.content());
        } catch (IOException failure) {
            throw new UncheckedIOException("Workspace file could not be previewed", failure);
        }
    }

    public AppProtocol.WorkspaceFilePreviewResult open(AppProtocol.WorkspaceFileOpenParams params) {
        Objects.requireNonNull(params, "params");
        try {
            WorkspaceReferenceService.FilePreview preview =
                    workspace.openFile(params.path(), params.startLine(), params.maxLines(), params.maxBytes());
            return new AppProtocol.WorkspaceFilePreviewResult(preview.id(), preview.path(), preview.sha256(),
                    preview.totalBytes(), preview.startLine(), preview.endLine(), preview.totalLines(),
                    preview.truncated(), preview.content());
        } catch (IOException failure) {
            throw new UncheckedIOException("Workspace file could not be opened", failure);
        }
    }

    private static AppProtocol.WorkspaceReferenceCandidate toProtocol(WorkspaceReferenceService.Candidate candidate) {
        return new AppProtocol.WorkspaceReferenceCandidate(candidate.id(),
                candidate.kind() == WorkspaceReferenceService.ReferenceKind.FILE
                ? AppProtocol.WorkspaceReferenceKind.FILE
                : AppProtocol.WorkspaceReferenceKind.DIRECTORY, candidate.path(), candidate.label(), candidate.bytes());
    }

    private static WorkspaceReferenceService.ReferenceKind toCodeKind(AppProtocol.WorkspaceReferenceKind kind) {
        return switch (Objects.requireNonNull(kind, "kind")) {
            case FILE -> WorkspaceReferenceService.ReferenceKind.FILE;
            case DIRECTORY -> WorkspaceReferenceService.ReferenceKind.DIRECTORY;
        };
    }

    private static ResolvedWorkspaceReference resolved(WorkspaceReferenceService.ResolvedReference reference) {
        return new ResolvedWorkspaceReference(reference.id(),
                reference.kind() == WorkspaceReferenceService.ReferenceKind.FILE
                ? AppProtocol.WorkspaceReferenceKind.FILE
                : AppProtocol.WorkspaceReferenceKind.DIRECTORY, reference.path(), reference.bytes(), reference.sha256(),
                reference.coverage().name(), reference.reasons());
    }

    public record ResolvedWorkspaceReference(String id, AppProtocol.WorkspaceReferenceKind kind, String path, long bytes,
            String digest, String coverage, List<String> reasons) {
        public ResolvedWorkspaceReference {
            reasons = List.copyOf(Objects.requireNonNull(reasons, "reasons"));
        }
    }
}
