package com.alibaba.compileflow.agent.session.file;

import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.session.SessionConflictException;
import com.alibaba.compileflow.agent.api.session.SessionAppendRejectedException;
import com.alibaba.compileflow.agent.api.session.SessionEntry;
import com.alibaba.compileflow.agent.api.session.SessionSnapshot;
import com.alibaba.compileflow.agent.api.session.SessionStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local JSONL store using optimistic versions, a stable lock file and atomic
 * snapshot replacement. It is intended for developer/local use, not as a
 * distributed database.
 */
public final class FileSessionStore implements SessionStore {

    private static final long MAX_SESSION_BYTES = 64L * 1024 * 1024;
    private static final ConcurrentHashMap<Path, LockEntry> JVM_LOCKS =
            new ConcurrentHashMap<>();

    private final Path directory;
    private final long maxSessionBytes;

    public FileSessionStore(Path directory) {
        this(directory, MAX_SESSION_BYTES);
    }

    public FileSessionStore(Path directory, long maxSessionBytes) {
        Objects.requireNonNull(directory, "directory");
        if (maxSessionBytes < 1_024
                || maxSessionBytes > MAX_SESSION_BYTES) {
            throw new IllegalArgumentException(
                    "maxSessionBytes must be in [1 KiB, 64 MiB]");
        }
        this.maxSessionBytes = maxSessionBytes;
        try {
            if (Files.isSymbolicLink(directory)) {
                throw new FileSessionStoreException(
                        "session.directory-symlink-rejected",
                        "Session directory must not be a symbolic link");
            }
            Files.createDirectories(directory);
            this.directory = directory.toRealPath();
            if (!Files.isDirectory(this.directory)) {
                throw new FileSessionStoreException(
                        "session.directory-invalid",
                        "Session storage path is not a directory");
            }
        } catch (FileSessionStoreException known) {
            throw known;
        } catch (IOException io) {
            throw storageFailure("Could not initialize session directory", io);
        }
    }

    @Override
    public CompletionStage<SessionSnapshot> load(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        try {
            return CompletableFuture.completedFuture(withSessionLock(
                    sessionId,
                    () -> snapshot(sessionId)));
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public CompletionStage<SessionSnapshot> append(
            SessionId sessionId,
            long expectedVersion,
            List<SessionEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(entries, "entries");
        List<SessionEntry> appended = List.copyOf(entries);
        try {
            SessionSnapshot result = withSessionLock(sessionId, () -> {
                SessionSnapshot current = snapshot(sessionId);
                if (current.version() != expectedVersion) {
                    throw new SessionConflictException(
                            "Session " + sessionId + " expected version "
                                    + expectedVersion + " but was "
                                    + current.version());
                }
                long next = expectedVersion + 1;
                for (SessionEntry entry : appended) {
                    if (entry.sequence() != next) {
                        throw new IllegalArgumentException(
                                "Session entry sequence must be " + next);
                    }
                    next++;
                }
                if (appended.isEmpty()) {
                    return current;
                }
                List<SessionEntry> combined = new ArrayList<>(
                        current.entries());
                combined.addAll(appended);
                writeAtomically(sessionId, combined);
                return new SessionSnapshot(
                        sessionId, combined.size(), combined);
            });
            return CompletableFuture.completedFuture(result);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private SessionSnapshot snapshot(SessionId sessionId) {
        Path data = dataPath(sessionId);
        if (!Files.exists(data)) {
            return SessionSnapshot.empty(sessionId);
        }
        try {
            if (Files.isSymbolicLink(data) || !Files.isRegularFile(data)) {
                throw new FileSessionStoreException(
                        "session.data-file-invalid",
                        "Session data path must be a regular file");
            }
            long size = Files.size(data);
            if (size > maxSessionBytes) {
                throw new FileSessionStoreException(
                        "session.too-large",
                        "Session exceeds configured byte limit");
            }
            List<String> lines = Files.readAllLines(
                    data, StandardCharsets.UTF_8);
            List<SessionEntry> entries = new ArrayList<>(lines.size());
            long expectedSequence = 1;
            for (String line : lines) {
                if (line.isBlank()) {
                    throw new FileSessionStoreException(
                            "session.invalid-jsonl",
                            "Session JSONL contains an empty line");
                }
                SessionEntry entry = SessionJsonCodec.decode(line, sessionId);
                if (entry.sequence() != expectedSequence) {
                    throw new FileSessionStoreException(
                            "session.sequence-gap",
                            "Session sequence must be contiguous at "
                                    + expectedSequence);
                }
                entries.add(entry);
                expectedSequence++;
            }
            return new SessionSnapshot(sessionId, entries.size(), entries);
        } catch (FileSessionStoreException known) {
            throw known;
        } catch (IOException io) {
            throw storageFailure("Could not read session", io);
        }
    }

    private void writeAtomically(
            SessionId sessionId, List<SessionEntry> entries) {
        Path temporary = null;
        try {
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            for (SessionEntry entry : entries) {
                byte[] encoded = SessionJsonCodec.encode(sessionId, entry);
                if ((long) content.size() + encoded.length
                        > maxSessionBytes) {
                    throw new SessionAppendRejectedException(
                            "session.too-large",
                            "Session exceeds configured byte limit");
                }
                content.writeBytes(encoded);
            }
            String key = storageKey(sessionId);
            temporary = Files.createTempFile(
                    directory, key + "-", ".jsonl.tmp");
            try (FileChannel channel = FileChannel.open(
                    temporary,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(content.toByteArray());
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(
                        temporary,
                        dataPath(sessionId),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new FileSessionStoreException(
                        "session.atomic-move-unsupported",
                        "Filesystem does not support atomic session replacement",
                        unsupported);
            }
            temporary = null;
            forceDirectory();
        } catch (FileSessionStoreException known) {
            throw known;
        } catch (IOException io) {
            throw storageFailure("Could not persist session", io);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // A stale temp file is recoverable and never read as session data.
                }
            }
        }
    }

    private <T> T withSessionLock(
            SessionId sessionId, LockedOperation<T> operation) {
        Path lockPath = lockPath(sessionId);
        LockEntry entry = JVM_LOCKS.compute(lockPath, (ignored, current) -> {
            LockEntry selected = current == null ? new LockEntry() : current;
            selected.users++;
            return selected;
        });
        entry.lock.lock();
        try (FileChannel channel = FileChannel.open(
                lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE)) {
            FileLock fileLock = channel.lock();
            try {
                return operation.run();
            } finally {
                fileLock.release();
            }
        } catch (IOException io) {
            throw storageFailure("Could not lock session", io);
        } finally {
            entry.lock.unlock();
            JVM_LOCKS.computeIfPresent(lockPath, (ignored, current) -> {
                if (current != entry) {
                    return current;
                }
                current.users--;
                return current.users == 0 ? null : current;
            });
        }
    }

    private void forceDirectory() {
        try (FileChannel channel = FileChannel.open(
                directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (UnsupportedOperationException ignored) {
            // Atomic replacement remains valid; directory fsync is platform-specific.
        } catch (IOException ignored) {
            // Some supported filesystems do not expose directories as channels.
        }
    }

    private Path dataPath(SessionId sessionId) {
        return directory.resolve(storageKey(sessionId) + ".jsonl");
    }

    private Path lockPath(SessionId sessionId) {
        return directory.resolve(storageKey(sessionId) + ".lock");
    }

    private static String storageKey(SessionId sessionId) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(sessionId.value().getBytes(
                                    StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(
                    "SHA-256 is required by Java", impossible);
        }
    }

    private static FileSessionStoreException storageFailure(
            String message, IOException cause) {
        return new FileSessionStoreException(
                "session.storage-failed", message, cause);
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run();
    }

    /** Usage count is mutated only inside ConcurrentHashMap.compute. */
    private static final class LockEntry {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
    }
}
