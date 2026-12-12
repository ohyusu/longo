package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.session.codec.SessionEntryCodec;
import io.github.ohyusu.longo.session.codec.SessionEntryCodecException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local JSONL store with optimistic versions and atomic snapshot replacement.
 * Only version-five entries are accepted; unsupported schemas fail closed.
 * Cooperative writers must use the same format and stable lock files. This is
 * not a distributed database. On the default Windows provider atomic replacement
 * does not promise power-loss durability for the directory entry.
 */
public final class FileSessionStore implements SessionStore {
    private static final long MAX_SESSION_BYTES = 64L * 1024 * 1024;
    private static final int MAX_ENTRIES = 100_000;
    private static final ConcurrentHashMap<Path, LockEntry> JVM_LOCKS = new ConcurrentHashMap<>();
    private static final System.Logger LOG = System.getLogger(FileSessionStore.class.getName());
    private final Path directory;
    private final long maxSessionBytes;
    private final FileIo io;
    private final CleanupReporter reporter;

    /**
     * Creates a local store with a 64 MiB limit per session.
     * @param directory regular non-symlink storage directory
     */
    public FileSessionStore(Path directory) {
        this(directory, MAX_SESSION_BYTES);
    }

    /**
     * Creates a local store with an explicit physical snapshot capacity.
     * @param directory regular non-symlink storage directory
     * @param maxSessionBytes maximum complete bytes for one session snapshot
     */
    public FileSessionStore(Path directory, long maxSessionBytes) {
        this(directory, maxSessionBytes, new FileIo(), (stage, operation, committed, version, failure) -> LOG.log(System.Logger.Level.WARNING,
                "session.cleanup-failed stage={0} operation={1} committed={2} version={3} exception={4}", stage,
                operation, committed, version, failure.getClass().getName()));
    }

    FileSessionStore(Path directory, long maxSessionBytes, FileIo io, CleanupReporter reporter) {
        Objects.requireNonNull(directory, "directory");
        this.io = Objects.requireNonNull(io, "io");
        this.reporter = Objects.requireNonNull(reporter, "reporter");
        if (maxSessionBytes < 1024 || maxSessionBytes > MAX_SESSION_BYTES) {
            throw new IllegalArgumentException("maxSessionBytes must be in [1 KiB, 64 MiB]");
        }
        this.maxSessionBytes = maxSessionBytes;
        try {
            if (Files.isSymbolicLink(directory)) {
                throw failure("session.directory-symlink-rejected", "Session directory must not be a symbolic link");
            }
            Files.createDirectories(directory);
            this.directory = directory.toRealPath();
            if (!Files.isDirectory(this.directory)) {
                throw failure("session.directory-invalid", "Session storage path is not a directory");
            }
        } catch (IOException error) {
            throw storageFailure(error);
        }
    }

    @Override
    public CompletionStage<SessionHead> head(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        try {
            return CompletableFuture.completedFuture(withSessionLocks(sessionId, "head", context -> {
                ScanSummary scan = scan(sessionId, null, null, null);
                context.version = scan.count;
                return new SessionHead(sessionId, scan.count);
            }));
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    @Override
    public CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
        Objects.requireNonNull(cursor, "cursor");
        if (maxEntries < 1 || maxEntries > SessionStore.MAX_PAGE_ENTRIES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("maxEntries must be in [1, 100000]"));
        }
        try {
            return CompletableFuture.completedFuture(withSessionLocks(cursor.sessionId(), "page", context -> {
                PageWindow window = new PageWindow(cursor, maxEntries);
                ScanSummary scan = scan(cursor.sessionId(), null, window, null);
                context.version = scan.count;
                SessionCursor bound = cursor.bound() ? cursor : cursor.bind(scan.count);
                if (bound.snapshotVersion() > scan.count) {
                    throw new IllegalArgumentException("cursor snapshot is newer than the session head");
                }
                long nextSequence = bound.nextSequence() + window.entries.size();
                Optional<SessionCursor> next = nextSequence <= bound.snapshotVersion()
                        ? Optional.of(new SessionCursor(bound.sessionId(), bound.snapshotVersion(), nextSequence))
                        : Optional.empty();
                return new SessionPage(new SessionHead(bound.sessionId(), bound.snapshotVersion()), bound,
                        window.entries, next);
            }));
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    @Override
    public CompletionStage<SessionCommit> append(SessionId sessionId, long expectedVersion, List<SessionEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(entries, "entries");
        if (entries.size() > MAX_ENTRIES) {
            return CompletableFuture.failedFuture(capacity());
        }
        List<SessionEntry> appended = new ArrayList<>();
        var iterator = entries.iterator();
        while (iterator.hasNext()) {
            if (appended.size() == MAX_ENTRIES) {
                return CompletableFuture.failedFuture(capacity());
            }
            appended.add(Objects.requireNonNull(iterator.next(), "entry"));
        }
        try {
            return CompletableFuture.completedFuture(withSessionLocks(sessionId, "append", context -> {
                Set<MessageId> target = appended.isEmpty() ? null : new HashSet<>();
                ScanSummary current = scan(sessionId, target, null, null);
                context.version = current.count;
                if (current.count != expectedVersion) {
                    throw new SessionConflictException("Session expected version does not match its current head");
                }
                long next = expectedVersion + 1;
                for (SessionEntry entry : appended) {
                    if (entry.sequence() != next++) {
                        throw new IllegalArgumentException("Session entry sequence must be contiguous after its head");
                    }
                }
                if (appended.isEmpty()) {
                    return new SessionCommit(new SessionHead(sessionId, current.count), expectedVersion, 0);
                }
                if (current.count + appended.size() > MAX_ENTRIES) {
                    throw capacity();
                }
                for (SessionEntry entry : appended) {
                    if (!target.add(entry.message().id())) {
                        throw duplicate();
                    }
                }
                SessionCommit commit = new SessionCommit(new SessionHead(sessionId, current.count + appended.size()),
                        expectedVersion, appended.size());
                publish(sessionId, current, appended, context, commit.head().version());
                return commit;
            }));
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private ScanSummary scan(SessionId sessionId, Set<MessageId> target, PageWindow window, EntrySink sink)
            throws IOException {
        Path data = dataPath(sessionId);
        BasicFileAttributes before;
        try {
            before = io.attributes(data);
        } catch (NoSuchFileException missing) {
            return new ScanSummary(0, null, null);
        }
        if (!before.isRegularFile()) {
            throw failure("session.data-file-invalid", "Session data path must be a regular file");
        }
        if (before.size() > maxSessionBytes) {
            throw readCapacity();
        }
        InputStream[] source = new InputStream[1];
        Throwable primary = null;
        try {
            io.openSource(data, value -> source[0] = value);
            InputStream observed = new InputStream() {
                @Override
                public int read(byte[] bytes, int offset, int length) throws IOException {
                    return io.readSource(source[0], data, bytes, offset, length);
                }

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
                }
            };
            SessionRecordReader reader = new SessionRecordReader(observed, maxSessionBytes);
            Set<MessageId> ids = target == null ? new HashSet<>() : target;
            long count = 0;
            long charged = 0;
            SessionRecordReader.Record record;
            while ((record = reader.next()) != null) {
                if (record.bytes().length == 0) {
                    throw failure("session.invalid-jsonl", "Session JSONL contains an empty line");
                }
                if (record.separator() != SessionRecordReader.Separator.LF) {
                    throw failure("session.invalid-jsonl", "Version-five records require a final LF separator");
                }
                long charge = record.bytes().length + 1L;
                if (charge > maxSessionBytes - charged) {
                    throw readCapacity();
                }
                charged += charge;
                if (count == MAX_ENTRIES) {
                    throw failure("session.capacity-entries", "Retained session exceeds its entry limit");
                }
                SessionEntry entry = decodeEntry(sessionId, record.bytes());
                if (!ids.add(entry.message().id())) {
                    throw failure("session.journal-duplicate-message-id",
                            "Retained session message identities must be unique");
                }
                if (entry.sequence() != ++count) {
                    throw failure("session.sequence-gap", "Retained session sequence must be contiguous");
                }
                if (window != null) {
                    window.accept(entry);
                }
                if (sink != null) {
                    sink.accept(entry);
                }
            }
            BasicFileAttributes after = io.attributes(data);
            if (reader.bytesRead() != before.size() || charged != reader.bytesRead() || !sameFile(before, after)) {
                throw changed();
            }
            return new ScanSummary(count, before, reader.digest());
        } catch (IOException | RuntimeException | Error error) {
            primary = error;
            throw error;
        } finally {
            if (source[0] != null) {
                try {
                    io.closeSource(source[0], data);
                } catch (IOException | RuntimeException closeFailure) {
                    if (primary != null) {
                        if (primary != closeFailure) {
                            primary.addSuppressed(closeFailure);
                        }
                    } else {
                        throw closeFailure;
                    }
                }
            }
        }
    }

    private static SessionEntry decodeEntry(SessionId id, byte[] bytes) {
        try {
            return SessionEntryCodec.decode(id, bytes, Math.min(bytes.length, SessionEntryCodec.MAX_ENTRY_BYTES));
        } catch (SessionEntryCodecException error) {
            throw switch (error.reason()) {
                case CONTENT_REPRESENTATION_UNAVAILABLE -> failure("session.content-representation-unavailable",
                        "Retained content representation is unavailable");
                case SESSION_MISMATCH -> failure("session.identity-mismatch", "Retained session identity does not match");
                case ENTRY_TOO_LARGE -> readCapacity();
                case UNSUPPORTED_SCHEMA -> failure("session.unsupported-schema", "Unsupported retained session schema");
                default -> failure("session.decode-failed", "Invalid retained session entry");
            };
        }
    }

    private void publish(SessionId id, ScanSummary first, List<SessionEntry> appended, Operation context, long version)
            throws IOException {
        Path[] temporary = new Path[1];
        FileChannel[] channel = new FileChannel[1];
        boolean closeAttempted = false;
        Throwable primary = null;
        try {
            io.createTemp(directory, SessionStorageKey.of(id) + "-", value -> temporary[0] = value);
            io.openTemp(temporary[0], value -> channel[0] = value);
            long[] remaining = {maxSessionBytes};
            EntrySink writer = entry -> writeEntry(id, entry, channel[0], temporary[0], remaining);
            ScanSummary second = scan(id, null, null, writer);
            if (!first.sameSource(second)) {
                throw changed();
            }
            for (SessionEntry entry : appended) {
                writer.accept(entry);
            }
            io.forceTemp(channel[0], temporary[0]);
            closeAttempted = true;
            io.closeTemp(channel[0], temporary[0]);
            context.phase = PublishPhase.TEMP_DURABLE;
            context.phase = PublishPhase.MOVE_ATTEMPTED;
            try {
                io.atomicReplace(temporary[0], dataPath(id));
            } catch (AtomicMoveNotSupportedException unsupported) {
                context.phase = PublishPhase.TEMP_DURABLE;
                throw new FileSessionStoreException("session.atomic-move-unsupported",
                        "Filesystem does not support atomic session replacement", unsupported);
            } catch (IOException error) {
                throw uncertain(error);
            }
            context.phase = PublishPhase.REPLACED;
            forceDirectory(context, version);
        } catch (IOException | RuntimeException | Error error) {
            primary = error;
            throw error;
        } finally {
            if (channel[0] != null && !closeAttempted) {
                try {
                    io.closeTemp(channel[0], temporary[0]);
                } catch (IOException | RuntimeException cleanup) {
                    cleanupFailure(context, "temp-close", primary, cleanup);
                }
            }
            if (temporary[0] != null && context.phase.ordinal() < PublishPhase.MOVE_ATTEMPTED.ordinal()) {
                try {
                    io.deleteTemp(temporary[0]);
                } catch (IOException | RuntimeException cleanup) {
                    cleanupFailure(context, "temp-delete", primary, cleanup);
                }
            }
        }
    }

    private void writeEntry(SessionId id, SessionEntry entry, FileChannel channel, Path temporary, long[] remaining)
            throws IOException {
        if (remaining[0] < 1) {
            throw appendCapacity();
        }
        byte[] bytes;
        try {
            bytes = SessionEntryCodec.encode(id, entry,
                    (int) Math.min(SessionEntryCodec.MAX_ENTRY_BYTES, remaining[0] - 1));
        } catch (SessionEntryCodecException error) {
            if (error.reason() == SessionEntryCodecException.Reason.ENTRY_TOO_LARGE) {
                throw appendCapacity();
            }
            throw new SessionAppendRejectedException("session.encode-rejected", "Session entry cannot be retained");
        }
        write(channel, temporary, ByteBuffer.wrap(bytes));
        write(channel, temporary, ByteBuffer.wrap(new byte[] {'\n'}));
        remaining[0] -= bytes.length + 1L;
    }

    private void write(FileChannel channel, Path path, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) {
            if (io.writeTemp(channel, path, bytes) <= 0) {
                throw new IOException("Temporary channel made no progress");
            }
        }
    }

    private void forceDirectory(Operation context, long version) {
        if (defaultWindowsFileSystem(directory)) {
            context.phase = PublishPhase.COMMITTED;
            context.version = version;
            return;
        }
        FileChannel[] channel = new FileChannel[1];
        Throwable primary = null;
        try {
            io.openDirectory(directory, value -> channel[0] = value);
            io.forceDirectory(channel[0], directory);
            context.phase = PublishPhase.COMMITTED;
            context.version = version;
        } catch (IOException | UnsupportedOperationException error) {
            primary = uncertain(error);
            throw (FileSessionStoreException) primary;
        } catch (RuntimeException | Error error) {
            primary = error;
            throw error;
        } finally {
            if (channel[0] != null) {
                try {
                    io.closeDirectory(channel[0], directory);
                } catch (IOException | RuntimeException cleanup) {
                    cleanupFailure(context, "directory-close", primary, cleanup);
                }
            }
        }
    }

    private <T> T withSessionLocks(SessionId id, String operation, LockedOperation<T> body) {
        Operation context = new Operation(operation);
        List<LockHandle> handles = new ArrayList<>(1);
        Throwable primary = null;
        T result = null;
        try {
            acquire(lockPath(id), handles);
            result = body.run(context);
        } catch (IOException error) {
            primary = storageFailure(error);
        } catch (RuntimeException | Error error) {
            primary = error;
        } finally {
            for (int index = handles.size() - 1; index >= 0; index--) {
                Throwable cleanup = release(handles.get(index), context);
                if (cleanup != null) {
                    if (primary != null) {
                        primary = mergeFailure(primary, cleanup);
                    } else if (cleanup instanceof Error || context.phase != PublishPhase.COMMITTED) {
                        primary = cleanup instanceof Error
                                ? cleanup
                                : new FileSessionStoreException("session.storage-failed", "Session lock cleanup failed",
                                        cleanup);
                    }
                }
            }
        }
        if (primary instanceof Error error) {
            throw error;
        }
        if (primary instanceof RuntimeException error) {
            throw error;
        }
        return result;
    }

    private void acquire(Path path, List<LockHandle> handles) throws IOException {
        LockEntry entry = JVM_LOCKS.compute(path, (ignored, current) -> {
            LockEntry selected = current == null ? new LockEntry() : current;
            selected.users++;
            return selected;
        });
        LockHandle handle = new LockHandle(path, entry);
        handles.add(handle);
        io.before(FileIo.Point.JVM_LOCK_ACQUIRE, path);
        try {
            entry.lock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new FileLockInterruptionException();
        }
        handle.jvmAcquired = true;
        io.after(FileIo.Point.JVM_LOCK_ACQUIRE, path);
        if (entry.poisoned != null) {
            throw failure("session.lock-recovery-required", "Session lock requires process recovery");
        }
        io.openLock(path, value -> handle.channel = value);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw failure("session.lock-file-invalid", "Session lock path must be a regular file");
        }
        io.acquireLock(handle.channel, path, value -> handle.fileLock = value);
    }

    private Throwable release(LockHandle handle, Operation context) {
        Throwable failure = null;
        try {
            if (handle.fileLock != null) {
                try {
                    io.releaseLock(handle.fileLock, handle.path, () -> handle.lockReleased = true);
                } catch (IOException | RuntimeException | Error error) {
                    failure = error;
                    diagnostic(context, "lock-release", error);
                }
            }
        } finally {
            try {
                if (handle.channel != null) {
                    try {
                        if (handle.closeState == CloseState.NEVER_ATTEMPTED && handle.channel.isOpen()) {
                            handle.closeState = CloseState.CLOSE_UNCERTAIN;
                            io.closeLock(handle.channel, handle.path, () -> {
                                handle.closeState = CloseState.CONFIRMED_CLOSED;
                                handle.lockReleased = true;
                            });
                        } else if (handle.closeState != CloseState.CONFIRMED_CLOSED) {
                            handle.closeState = CloseState.CLOSE_UNCERTAIN;
                            throw new IOException("Lock channel retirement is unconfirmed");
                        }
                    } catch (IOException | RuntimeException | Error error) {
                        failure = mergeFailure(failure, error);
                        diagnostic(context, "lock-close", error);
                    } finally {
                        if (handle.closeState != CloseState.CONFIRMED_CLOSED || !handle.lockReleased) {
                            handle.entry.poisoned = handle;
                        }
                    }
                }
            } finally {
                if (handle.jvmAcquired) {
                    handle.entry.lock.unlock();
                }
                JVM_LOCKS.computeIfPresent(handle.path, (ignored, current) -> {
                    if (current != handle.entry) {
                        return current;
                    }
                    current.users--;
                    return current.users == 0 && current.poisoned == null ? null : current;
                });
            }
        }
        return failure;
    }

    private static Throwable mergeFailure(Throwable primary, Throwable additional) {
        if (primary == null) {
            return additional;
        }
        if (primary == additional) {
            return primary;
        }
        if (additional instanceof Error && !(primary instanceof Error)) {
            additional.addSuppressed(primary);
            return additional;
        }
        primary.addSuppressed(additional);
        return primary;
    }

    private void cleanupFailure(Operation context, String stage, Throwable primary, Throwable cleanup) {
        if (primary != null && primary != cleanup) {
            primary.addSuppressed(cleanup);
        }
        diagnostic(context, stage, cleanup);
    }

    private void diagnostic(Operation context, String stage, Throwable failure) {
        try {
            reporter.report(stage, context.kind, context.phase == PublishPhase.COMMITTED, context.version, failure);
        } catch (RuntimeException ignored) {
            System.err.println("session.cleanup-failed reporter-failed");
        }
    }

    private Path dataPath(SessionId id) {
        return directory.resolve(SessionStorageKey.of(id) + ".jsonl");
    }

    private Path lockPath(SessionId id) {
        return directory.resolve(SessionStorageKey.of(id) + ".lock");
    }

    private static boolean defaultWindowsFileSystem(Path path) {
        return path.getFileSystem().equals(FileSystems.getDefault()) && "\\"
                    .equals(path.getFileSystem().getSeparator());
    }

    private static boolean sameFile(BasicFileAttributes before, BasicFileAttributes after) {
        return before.isRegularFile() && after.isRegularFile() && before.size() == after.size()
                && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }

    private static FileSessionStoreException failure(String code, String message) {
        return new FileSessionStoreException(code, message);
    }

    private static FileSessionStoreException storageFailure(IOException cause) {
        return new FileSessionStoreException("session.storage-failed", "Session storage operation failed", cause);
    }

    private static FileSessionStoreException uncertain(Throwable cause) {
        return new FileSessionStoreException("session.commit-uncertain",
                "Session publication is uncertain; reload the head before retrying", cause);
    }

    private static FileSessionStoreException changed() {
        return failure("session.data-file-changed", "Session data file changed while it was being read");
    }

    private static FileSessionStoreException readCapacity() {
        return failure("session.too-large", "Session exceeds configured byte limit");
    }

    private static SessionAppendRejectedException appendCapacity() {
        return new SessionAppendRejectedException("session.too-large", "Session exceeds configured byte limit");
    }

    private static SessionAppendRejectedException capacity() {
        return new SessionAppendRejectedException("session.capacity-entries", "Session exceeds its entry limit");
    }

    private static SessionAppendRejectedException duplicate() {
        return new SessionAppendRejectedException("session.duplicate-message-id",
                "Session message identities must be unique");
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run(Operation operation) throws IOException;
    }

    @FunctionalInterface
    private interface EntrySink {
        void accept(SessionEntry entry) throws IOException;
    }

    private enum PublishPhase {
        NOT_PUBLISHED,
        TEMP_DURABLE,
        MOVE_ATTEMPTED,
        REPLACED,
        COMMITTED
    }

    private enum CloseState {
        NEVER_ATTEMPTED,
        CONFIRMED_CLOSED,
        CLOSE_UNCERTAIN
    }

    private static final class Operation {
        private final String kind;
        private PublishPhase phase = PublishPhase.NOT_PUBLISHED;
        private long version = -1;

        private Operation(String kind) {
            this.kind = kind;
        }
    }

    private record ScanSummary(long count, BasicFileAttributes attributes,
            byte[] sha256) {
        private boolean sameSource(ScanSummary other) {
            if (attributes == null || other.attributes == null) {
                return attributes == null && other.attributes == null;
            }
            return count == other.count && sameFile(attributes, other.attributes)
                    && Arrays.equals(sha256, other.sha256);
        }
    }

    private static final class PageWindow {
        private final SessionCursor cursor;
        private final int maximum;
        private final List<SessionEntry> entries = new ArrayList<>();

        private PageWindow(SessionCursor cursor, int maximum) {
            this.cursor = cursor;
            this.maximum = maximum;
        }

        private void accept(SessionEntry entry) {
            if (entries.size() < maximum && entry.sequence() >= cursor.nextSequence()
                    && (!cursor.bound() || entry.sequence() <= cursor.snapshotVersion())) {
                entries.add(entry);
            }
        }
    }

    private static final class LockEntry {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
        private volatile LockHandle poisoned;
    }

    private static final class LockHandle {
        private final Path path;
        private final LockEntry entry;
        private boolean jvmAcquired;
        private FileChannel channel;
        private FileLock fileLock;
        private boolean lockReleased;
        private CloseState closeState = CloseState.NEVER_ATTEMPTED;

        private LockHandle(Path path, LockEntry entry) {
            this.path = path;
            this.entry = entry;
        }
    }
}
