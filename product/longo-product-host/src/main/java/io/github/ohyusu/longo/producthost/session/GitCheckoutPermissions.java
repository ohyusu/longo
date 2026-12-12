package io.github.ohyusu.longo.producthost.session;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.eclipse.jgit.lib.FileMode;

/** Checks the POSIX mode of regular files that the authorized two-tree checkout will replace or create. */
final class GitCheckoutPermissions {
    private record Defaults(int regular, int executable) {}
    private final Map<Path, Defaults> parents = new HashMap<>();
    private final Map<Path, Integer> expected = new HashMap<>();

    static GitCheckoutPermissions inspect(Path reviewed, Path destination, List<GitResourceObjects.Entry> before,
            List<GitResourceObjects.Entry> after, WorkspaceResourcePlan.CheckoutPolicy policy, GitResourceFiles.Budget budget) throws IOException {
        var result = new GitCheckoutPermissions();
        var previous = new HashMap<String, GitResourceObjects.Entry>();
        for (var entry : before) previous.put(entry.path(), entry);
        int addedPermissions = 0;
        for (var entry : after) {
            budget.tick();
            if (isLink(entry, policy)) continue;
            var old = previous.remove(entry.path());
            if (old != null && old.mode().equals(entry.mode()) && old.objectId().equals(entry.objectId())) continue;
            Path target = destination.resolve(entry.path());
            Path source = reviewed.resolve(entry.path());
            GitResourceFiles.canonicalDirectory(source.getParent());
            int reviewedMode = regularMode(source);
            Path parent = target.getParent();
            Defaults defaults = result.defaultsFor(parent, destination);
            boolean executable = policy.fileMode() && entry.mode().equals(FileMode.EXECUTABLE_FILE);
            int produced = executable ? defaults.executable() : defaults.regular();
            if (reviewedMode != produced || (executable && (produced & 0100) == 0)) throw mismatch();
            // A file-to-directory transition may make this leaf unreachable until checkout.
            // Likewise, never follow a previous symlink in a parent to inspect an unrelated file.
            boolean replacingRegular = old != null && !isLink(old, policy);
            if (replacingRegular || (Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) && parent.toRealPath().equals(parent)
                    && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
                boolean togglesExecute = old != null && policy.fileMode()
                        && (old.mode().equals(FileMode.EXECUTABLE_FILE) != entry.mode().equals(FileMode.EXECUTABLE_FILE));
                // Git authorizes execute bits only for an actual file-mode transition.
                int compare = togglesExecute ? 07666 : 07777;
                if (((regularMode(target) ^ produced) & compare) != 0) throw mismatch();
            }
            result.expected.put(target, produced);
            if (old == null || isLink(old, policy)) addedPermissions |= produced;
        }
        // Git represents even an edited rename as a removal plus an addition. Check all possible
        // additions together so an unrelated ordinary rename needs neither similarity search nor quadratic work.
        if (addedPermissions != 0) {
            for (var removed : previous.values()) {
                budget.tick();
                if (isLink(removed, policy)) continue;
                Path file = destination.resolve(removed.path());
                int prior = regularMode(file);
                int additional = addedPermissions & ~prior;
                if (additional == 0) continue;
                // A different parent can grant wider read/write access even if both modes are locally ordinary.
                if ((additional & 0666) != 0) throw mismatch();
                var defaults = result.defaultsFor(file.getParent(), destination);
                int ordinary = policy.fileMode() && removed.mode().equals(FileMode.EXECUTABLE_FILE)
                        ? defaults.executable() : defaults.regular();
                if (prior != ordinary) throw mismatch();
            }
        }
        return result;
    }

    private static boolean isLink(GitResourceObjects.Entry entry, WorkspaceResourcePlan.CheckoutPolicy policy) {
        return entry.mode().equals(FileMode.SYMLINK) && policy.symlinks();
    }

    private Defaults defaultsFor(Path parent, Path root) throws IOException {
        Defaults known = parents.get(parent);
        if (known != null) return known;
        // For new directories, reproduce normal mkdir inheritance below the nearest real parent.
        // Existing files or symlinks on the route may be scheduled for replacement by this checkout.
        Path ancestor = parent;
        while (!Files.isDirectory(ancestor, LinkOption.NOFOLLOW_LINKS) || !ancestor.toRealPath().equals(ancestor)) {
            if (ancestor.equals(root)) throw mismatch();
            ancestor = ancestor.getParent();
        }
        Defaults measured = probe(ancestor, parent.getNameCount() - ancestor.getNameCount());
        parents.put(parent, measured);
        return measured;
    }

    private static Defaults probe(Path directory, int missingDirectories) throws IOException {
        var ordinary = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxrwxrwx"));
        if (missingDirectories > 0) {
            Path child = Files.createTempDirectory(directory, ".longo-mode-", ordinary);
            try { return probe(child, missingDirectories - 1); }
            finally { removeProbe(child); }
        }
        // JGit's Checkout uses File.createTempFile in this parent, then adds executable bits before rename.
        Path regular = File.createTempFile(".longo-mode-", null, directory.toFile()).toPath();
        try {
            int mode = regularMode(regular);
            Path executable = Files.createTempFile(directory, ".longo-mode-", null, ordinary);
            try {
                int executableMode = regularMode(executable);
                if ((mode & ~0666) != 0 || (executableMode & ~0111) != mode) throw mismatch();
                return new Defaults(mode, executableMode);
            } finally { removeProbe(executable); }
        } finally { removeProbe(regular); }
    }

    static final class ProbeCleanupFailure extends IOException {
        ProbeCleanupFailure(Exception cause) { super("session.git-delivery-permissions-probe-cleanup-unconfirmed", cause); }
    }

    private static void removeProbe(Path path) throws ProbeCleanupFailure {
        try { Files.delete(path); }
        catch (IOException | RuntimeException failure) { throw new ProbeCleanupFailure(failure); }
    }

    // Called by JGit on its unpublished temporary file, before the atomic move into the worktree.
    void setTemporaryExecutable(Path file, boolean executable) throws IOException {
        Defaults defaults = parents.get(file.getParent());
        if (!executable || defaults == null || regularMode(file) != defaults.regular()) throw mismatch();
        Files.setAttribute(file, "unix:mode", defaults.executable(), LinkOption.NOFOLLOW_LINKS);
        if (regularMode(file) != defaults.executable()) throw mismatch();
    }

    void verify() throws IOException {
        for (var entry : expected.entrySet()) if (regularMode(entry.getKey()) != entry.getValue()) throw mismatch();
    }

    private static int regularMode(Path path) throws IOException {
        int mode = ((Number) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS)).intValue();
        if ((mode & 0170000) != 0100000) throw mismatch();
        return mode & 07777;
    }
    private static IOException mismatch() { return GitResourceFiles.failure("delivery-file-permissions-mismatch"); }
}
