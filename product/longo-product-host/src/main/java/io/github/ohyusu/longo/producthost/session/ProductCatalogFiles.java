package io.github.ohyusu.longo.producthost.session;

import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.forceDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.ownerOnlyFile;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import tools.jackson.databind.JsonNode;

/** Existing catalog file mechanics; no Session, resource or lifecycle authority. */
final class ProductCatalogFiles {
    private static final ConcurrentHashMap<Path, LockEntry> JVM_LOCKS = new ConcurrentHashMap<>();

    private ProductCatalogFiles() {}

    static <T> T withPackageLock(Path path, LockedOperation<T> operation) {
        LockEntry entry = JVM_LOCKS.compute(path, (ignored, current) -> {
            LockEntry selected = current == null ? new LockEntry() : current;
            selected.users++;
            return selected;
        });
        entry.lock.lock();
        try (FileChannel channel =
                FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw failure("session.catalog-lock-invalid", "Session package lock path must be a regular file");
            }
            ownerOnlyFile(path);
            try (FileLock lock = channel.lock()) {
                if (!lock.isValid()) {
                    throw failure("session.catalog-lock-invalid", "Session package lock could not be acquired");
                }
                return operation.run();
            }
        } catch (IOException failure) {
            throw failure("session.catalog-lock-failed", "Could not lock the session package", failure);
        } finally {
            entry.lock.unlock();
            JVM_LOCKS.computeIfPresent(path, (ignored, current) -> {
                if (current != entry) {
                    return current;
                }
                current.users--;
                return current.users == 0 ? null : current;
            });
        }
    }

    static void publish(Path staged, Path target, Path sessionsDirectory, Path stagingDirectory) {
        try {
            try {
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw failure("session.catalog-atomic-move-unsupported",
                        "Filesystem does not support atomic package publication", unsupported);
            } catch (FileAlreadyExistsException existing) {
                throw new IllegalArgumentException("Target session already exists", existing);
            }
            forcePublishedDirectory(sessionsDirectory, "Session package publication");
            forcePublishedDirectory(stagingDirectory, "Session staging publication");
        } catch (IOException failure) {
            throw failure("session.catalog-publish-failed", "Could not publish the session package", failure);
        }
    }

    static Path catalogDirectory(Path path, String label) throws IOException {
        try {
            return OwnerPrivateStateFiles.privateDirectory(path,
                    label);
        } catch (IllegalStateException invalid) {
            throw failure("session.catalog-entry-invalid", invalid.getMessage(), invalid);
        }
    }

    static BasicFileAttributes directoryAttributes(Path path, String label) throws IOException {
        BasicFileAttributes attributes =
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) {
            throw failure("session.catalog-entry-invalid", label + " must be a directory");
        }
        requireCatalogPrivate(path, label);
        return attributes;
    }

    static BasicFileAttributes regularAttributes(Path path, String label) throws IOException {
        BasicFileAttributes attributes =
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw failure("session.catalog-entry-invalid", label + " must be a regular file");
        }
        requireCatalogPrivate(path, label);
        return attributes;
    }

    static void requireCatalogPrivate(Path path, String label) throws IOException {
        try {
            OwnerPrivateStateFiles.requirePrivate(path, label);
        } catch (IllegalStateException invalid) {
            throw failure("session.catalog-file-permissions", invalid.getMessage(), invalid);
        }
    }

    static Set<String> propertyNames(JsonNode root) {
        Set<String> names = new HashSet<>();
        root.propertyNames().forEach(names::add);
        return names;
    }

    static boolean sameFile(BasicFileAttributes before, BasicFileAttributes after) {
        return before.isRegularFile() && after.isRegularFile() && before.size() == after.size()
                && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }

    static void forcePublishedDirectory(Path directory, String operation) {
        try {
            forceDirectory(directory);
        } catch (UnsupportedOperationException | IOException failure) {
            throw failure("session.catalog-commit-uncertain",
                    "Could not prove durable " + operation + "; reload the Session catalog before retrying", failure);
        }
    }

    static CatalogFailure failure(String code, String message) {
        return new CatalogFailure(code, message);
    }

    static CatalogFailure failure(String code, String message, Throwable cause) {
        return new CatalogFailure(code, message, cause);
    }

    @FunctionalInterface
    interface LockedOperation<T> {
        T run();
    }

    private static final class LockEntry {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
    }

    static final class CatalogFailure extends IllegalStateException {
        private final String reasonCode;

        private CatalogFailure(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode;
        }

        private CatalogFailure(String reasonCode, String message, Throwable cause) {
            super(message, cause);
            this.reasonCode = reasonCode;
        }

        String reasonCode() {
            return reasonCode;
        }
    }
}
