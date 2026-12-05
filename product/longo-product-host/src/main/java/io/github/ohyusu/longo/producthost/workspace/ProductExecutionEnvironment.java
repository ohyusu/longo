package io.github.ohyusu.longo.producthost.workspace;

import java.nio.file.Files;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Immutable execution checkout bound to one Product Session family.
 *
 * <p>The project workspace remains the control-plane identity used for task
 * discovery and owner-private state. This value is the data-plane directory
 * used by the Agent, terminal, review, revert and Git delivery.</p>
 */
public record ProductExecutionEnvironment(Kind kind, Path workspace, String ownerSessionId) {
    public enum Kind {
        LOCAL,
        WORKTREE
    }

    public ProductExecutionEnvironment {
        kind = Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(workspace, "workspace");
        ownerSessionId = Objects.requireNonNull(ownerSessionId, "ownerSessionId");
        if (!workspace.isAbsolute() || !workspace.normalize().equals(workspace)) {
            throw new IllegalArgumentException("Execution workspace must be an absolute normalized path");
        }
        if (kind == Kind.LOCAL && !ownerSessionId.isEmpty()) {
            throw new IllegalArgumentException("Local execution cannot have a managed-worktree owner");
        }
        if (kind == Kind.WORKTREE) {
            SessionId.of(ownerSessionId);
        }
    }

    public static ProductExecutionEnvironment local(Path workspace) {
        return new ProductExecutionEnvironment(Kind.LOCAL, existingWorkspace(workspace), "");
    }

    public static ProductExecutionEnvironment worktree(Path workspace, SessionId ownerSessionId) {
        return new ProductExecutionEnvironment(Kind.WORKTREE, existingWorkspace(workspace),
                Objects.requireNonNull(ownerSessionId, "ownerSessionId").value());
    }

    private static Path existingWorkspace(Path workspace) {
        try {
            Path canonical = Objects.requireNonNull(workspace, "workspace").toRealPath();
            if (!Files.isDirectory(canonical)) {
                throw new IllegalArgumentException("Execution workspace must be a directory");
            }
            return canonical;
        } catch (IOException failure) {
            throw new IllegalArgumentException("Execution workspace cannot be resolved", failure);
        }
    }
}
