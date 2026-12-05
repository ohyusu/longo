package io.github.ohyusu.longo.code.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Resolves untrusted model paths without following workspace symlinks.
 */
public final class WorkspacePaths {
    private static final int MAX_PATH_CHARACTERS = 4_096;
    private final Path root;

    static boolean isPrivateComponent(String name) {
        return name.startsWith(".longo-");
    }

    private WorkspacePaths(Path root) {
        this.root = root;
    }

    public static WorkspacePaths open(Path configuredRoot) throws IOException {
        Path absolute = Objects.requireNonNull(configuredRoot, "configuredRoot").toAbsolutePath().normalize();
        if (!Files.isDirectory(absolute)) {
            throw new IllegalArgumentException("Workspace root is not an existing directory: " + absolute);
        }
        Path canonical = absolute.toRealPath();
        return new WorkspacePaths(canonical);
    }

    public Path root() {
        return root;
    }

    public Path existingFile(String untrustedPath) throws IOException {
        Path target = resolve(untrustedPath);
        rejectSymlinks(target);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Path is not a regular file: " + untrustedPath);
        }
        return target;
    }

    public Path existingDirectory(String untrustedPath) throws IOException {
        Path target = resolve(untrustedPath);
        rejectSymlinks(target);
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Path is not a directory: " + untrustedPath);
        }
        return target;
    }

    public Path existingFileOrDirectory(String untrustedPath) throws IOException {
        Path target = resolve(untrustedPath);
        rejectSymlinks(target);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Path is not a regular file or directory: " + untrustedPath);
        }
        return target;
    }

    public Path newFile(String untrustedPath) throws IOException {
        Path target = resolve(untrustedPath);
        rejectSymlinks(target.getParent());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Path already exists: " + untrustedPath);
        }
        if (!Files.isDirectory(target.getParent(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Parent directory does not exist: " + untrustedPath);
        }
        return target;
    }

    /**
     * Resolves an absent file whose parent chain may not exist yet.
     */
    public Path newFileWithParents(String untrustedPath) throws IOException {
        Path target = resolve(untrustedPath);
        rejectSymlinks(target.getParent());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Path already exists: " + untrustedPath);
        }
        Path current = target.getParent();
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            current = current.getParent();
        }
        if (current == null || !current.startsWith(root) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(current)) {
            throw new IllegalArgumentException("Existing parent is not a real workspace directory: " + untrustedPath);
        }
        rejectSymlinks(current);
        return target;
    }

    public Path resolve(String untrustedPath) {
        String value = Objects.requireNonNull(untrustedPath, "path");
        if (value.isBlank() || value.length() > MAX_PATH_CHARACTERS) {
            throw new IllegalArgumentException("Workspace path must contain 1-4096 characters");
        }
        final Path relative;
        try {
            relative = Path.of(value);
        } catch (InvalidPathException invalid) {
            throw new IllegalArgumentException("Invalid workspace path: " + value, invalid);
        }
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("Workspace paths must be relative: " + value);
        }
        Path normalized = relative.normalize();
        if (normalized.getNameCount() == 0) {
            return root;
        }
        for (Path component : normalized) {
            String name = component.toString();
            if (name.equals("..") || name.equalsIgnoreCase(".git") || isPrivateComponent(name)) {
                throw new IllegalArgumentException("Reserved or escaping workspace path: " + value);
            }
        }
        Path target = root.resolve(normalized).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("Path escapes the workspace: " + value);
        }
        return target;
    }

    public String relative(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            throw new IllegalArgumentException("Path is outside the workspace: " + path);
        }
        String value = root.relativize(normalized).toString();
        return value.replace(path.getFileSystem().getSeparator(), "/");
    }

    /** Whether a canonical relative path fits the existing portable change and Diff contract. */
    static boolean canPublishChangePath(String path) {
        return !path.isBlank() && path.length() <= MAX_PATH_CHARACTERS && path.indexOf('\\') < 0;
    }

    public void rejectSymlinks(Path target) throws IOException {
        if (target == null || !target.normalize().startsWith(root)) {
            throw new IllegalArgumentException("Path is outside the workspace");
        }
        Path relative = root.relativize(target.normalize());
        Path current = root;
        for (Path component : relative) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException(
                        "Symbolic links are not allowed in workspace paths: " + relative(current));
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
        }
    }
}
