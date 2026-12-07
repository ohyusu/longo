package io.github.ohyusu.longo.producthost.statefile;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single Product boundary for owner-private durable state files.
 *
 * <p>This class deliberately owns only filesystem mechanics: non-link path
 * validation, owner-only permissions, JVM/OS locking, atomic publication and
 * directory durability. Domain stores continue to own schemas, revisions and
 * lifecycle rules.</p>
 */
public final class OwnerPrivateStateFiles {
    private static final Set<PosixFilePermission> UNSAFE_PERMISSIONS = EnumSet.of(PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
    private static final ConcurrentHashMap<Path, LockEntry> JVM_LOCKS = new ConcurrentHashMap<>();

    private OwnerPrivateStateFiles() {
    }

    public static Path privateDirectory(Path path, String label) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(label, "label");
        boolean existed = Files.exists(path, LinkOption.NOFOLLOW_LINKS);
        if (Files.isSymbolicLink(path)) {
            throw invalid(label + " directory must not be a symbolic link");
        }
        if (supportsPosix(path)) {
            Files.createDirectories(path,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectories(path);
        }
        Path real = canonicalDirectory(path, label);
        if (!existed) {
            ownerOnlyDirectory(real);
        }
        requirePrivate(real, label + " directory");
        return real;
    }

    /** Opens an existing private directory without creating or changing it. */
    public static Path existingPrivateDirectory(Path path, String label) throws IOException {
        Path real = canonicalDirectory(path, label);
        requirePrivate(real, label + " directory");
        return real;
    }

    private static Path canonicalDirectory(Path path, String label) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) {
            throw invalid(label + " must be a non-link directory");
        }
        return path.toRealPath();
    }

    public static Path prospectiveRealPath(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        Path requested = path.toAbsolutePath().normalize();
        Path existing = requested;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new IOException("State path has no existing filesystem ancestor");
        }
        if (Files.isSymbolicLink(existing)) {
            throw invalid("State path must not traverse a symbolic link (symlink)");
        }
        return existing.toRealPath().resolve(existing.relativize(requested)).normalize();
    }

    public static void requirePrivateRegularFile(Path path, String label) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(label, "label");
        if (Files.isSymbolicLink(path)) {
            throw invalid(label + " must be a regular non-link file; symbolic links are forbidden");
        }
        BasicFileAttributes attributes =
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw invalid(label + " must be a regular file");
        }
        requirePrivate(path, label);
    }

    public static void requirePrivate(Path path, String label) throws IOException {
        if (!supportsPosix(path)) {
            return;
        }
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (permissions.stream().anyMatch(UNSAFE_PERMISSIONS::contains)) {
            throw invalid(label + " must be owner-only");
        }
    }

    public static void ownerOnlyFile(Path path) throws IOException {
        if (supportsPosix(path)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
    }

    public static void ownerOnlyDirectory(Path path) throws IOException {
        if (supportsPosix(path)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        }
    }

    public static void forceDirectory(Path path) throws IOException {
        if (path.getFileSystem().equals(FileSystems.getDefault()) && "\\".equals(path.getFileSystem().getSeparator())) {
            return;
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    public static <T> T withLock(Path lockFile, String label, LockedOperation<T> operation) throws IOException {
        return withStableLock(lockFile, label, true, operation);
    }

    /** Opens only the original lock inode; ordinary store open must never repair a missing lock. */
    public static <T> T withExistingLock(Path lockFile, String label, LockedOperation<T> operation) throws IOException {
        return withStableLock(lockFile, label, false, operation);
    }

    /** Retains uncertain publication knowledge in the already-held original lock entry. */
    public static void retainUncertainOperation(Path lockFile, Throwable cause) {
        LockEntry entry = JVM_LOCKS.get(lockFile.toAbsolutePath().normalize());
        if (entry == null || !entry.lock.isHeldByCurrentThread())
            throw new IllegalStateException("Uncertain operation must retain its original held lock");
        if (entry.poison == null) entry.poison = Objects.requireNonNull(cause);
        else if (entry.poison != cause) entry.poison.addSuppressed(cause);
    }

    private static <T> T withStableLock(Path lockFile, String label, boolean create,
            LockedOperation<T> operation) throws IOException {
        Objects.requireNonNull(lockFile, "lockFile");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(operation, "operation");
        Path key = lockFile.toAbsolutePath().normalize();
        LockEntry local = JVM_LOCKS.computeIfAbsent(key, ignored -> new LockEntry());
        if (local.lock.isHeldByCurrentThread()) throw invalid(label + " cannot be acquired recursively");
        local.lock.lock();
        try {
            return withFileLock(key, local, label, create, operation);
        } finally {
            local.lock.unlock();
        }
    }

    private static <T> T withFileLock(Path key, LockEntry local, String label, boolean create,
            LockedOperation<T> operation) throws IOException {
        FileChannel channel = null;
        FileLock held = null;
        Throwable primary = null;
        try {
            if (local.poison != null) throw new IOException(label + " requires process recovery after an uncertain operation", local.poison);
            if (create && !Files.exists(key, LinkOption.NOFOLLOW_LINKS)) {
                var attributes = supportsPosix(key)
                        ? new java.nio.file.attribute.FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rw-------")) }
                        : new java.nio.file.attribute.FileAttribute<?>[0];
                try {
                    channel = FileChannel.open(key, Set.of(StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), attributes);
                } catch (java.nio.file.FileAlreadyExistsException raced) {
                    requirePrivateRegularFile(key, label);
                }
            }
            requirePrivateRegularFile(key, label);
            if (channel == null) channel = FileChannel.open(key, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            held = channel.lock();
            if (!held.isValid()) throw invalid(label + " could not be acquired");
            if (create) {
                channel.force(true);
                forceDirectory(key.getParent());
            }
            return operation.run();
        } catch (IOException | RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            Throwable retirement = null;
            if (held != null) {
                try { held.release(); } catch (IOException | RuntimeException | Error failure) { retirement = failure; }
            }
            if (channel != null) {
                try {
                    if (!channel.isOpen()) throw new IOException(label + " channel retirement is unconfirmed");
                    channel.close();
                } catch (IOException | RuntimeException | Error failure) {
                    if (retirement == null) retirement = failure;
                    else if (retirement != failure) retirement.addSuppressed(failure);
                }
            }
            if (retirement != null) {
                if (local.poison == null) local.poison = retirement;
                else if (local.poison != retirement) local.poison.addSuppressed(retirement);
                local.uncertainChannel = channel;
                local.uncertainLock = held;
            }
            if (retirement != null && retirement != primary) {
                if (primary != null) primary.addSuppressed(retirement);
                else if (retirement instanceof IOException failure) throw failure;
                else if (retirement instanceof RuntimeException failure) throw failure;
                else throw (Error) retirement;
            }
        }
    }

    // Entries are retained: uncertainty must survive every subsequent caller in this process.
    private static final class LockEntry {
        final ReentrantLock lock = new ReentrantLock();
        Throwable poison;
        FileChannel uncertainChannel;
        FileLock uncertainLock;
    }

    public static void atomicReplace(Path target, String label, OutputWriter writer) throws IOException {
        atomicWrite(target, label, true, writer);
    }

    public static void atomicCreate(Path target, String label, OutputWriter writer) throws IOException {
        atomicWrite(target, label, false, writer);
    }

    private static void atomicWrite(Path target, String label, boolean replace, OutputWriter writer) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(writer, "writer");
        Path directory = Objects.requireNonNull(target.getParent(), "target parent");
        Path staged = directory.resolve(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            try (FileChannel channel =
                    FileChannel.open(staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS)) {
                ownerOnlyFile(staged);
                OutputStream output = Channels.newOutputStream(channel);
                writer.write(output);
                output.flush();
                channel.force(true);
            }
            requirePrivateRegularFile(staged, label + " staged file");
            if (replace) {
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                // Atomic rename may replace an existing target even without REPLACE_EXISTING.
                // Publish the already-forced inode with an exclusive directory-entry creation.
                Files.createLink(target, staged);
            }
            forceDirectory(directory);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static boolean supportsPosix(Path path) throws IOException {
        Path probe = Files.exists(path, LinkOption.NOFOLLOW_LINKS) ? path : path.toAbsolutePath().getParent();
        while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
            probe = probe.getParent();
        }
        return probe != null && Files.getFileStore(probe).supportsFileAttributeView("posix");
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException(message);
    }

    @FunctionalInterface
    public interface OutputWriter {
        void write(OutputStream output) throws IOException;
    }

    @FunctionalInterface
    public interface LockedOperation<T> {
        T run() throws IOException;
    }
}
