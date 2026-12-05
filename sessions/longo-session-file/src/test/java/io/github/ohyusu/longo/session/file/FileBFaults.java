package io.github.ohyusu.longo.session.file;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Contract-only seam instrumentation, not a model of native platform recovery.
 */
class FileBFaults extends FileIo {
    final List<Event> events = new CopyOnWriteArrayList<>();
    final ConcurrentHashMap<String, AtomicInteger> counts = new ConcurrentHashMap<>();
    Point failBefore;
    Point failAfter;
    int failOccurrence = 1;

    @Override
    void before(Point point, Path path) throws IOException {
        events.add(new Event(false, point, path));
        int count = counts
            .computeIfAbsent("before:" + point, ignored -> new AtomicInteger())
            .incrementAndGet();
        if (point == failBefore && count == failOccurrence) {
            throw new IOException("injected-sensitive-value-not-for-production-log");
        }
    }

    @Override
    void after(Point point, Path path) throws IOException {
        events.add(new Event(true, point, path));
        int count = counts
            .computeIfAbsent("after:" + point, ignored -> new AtomicInteger())
            .incrementAndGet();
        if (point == failAfter && count == failOccurrence) {
            throw new IOException("injected-sensitive-value-not-for-production-log");
        }
    }

    int beforeCount(Point point) {
        return counts.getOrDefault("before:" + point, new AtomicInteger()).get();
    }

    int afterCount(Point point) {
        return counts.getOrDefault("after:" + point, new AtomicInteger()).get();
    }

    record Event(boolean after, Point point, Path path) {}

    record Report(String stage, String operation, boolean committed, long version, Throwable failure) {}

    static final class Reports implements CleanupReporter {
        final List<Report> values = new CopyOnWriteArrayList<>();
        boolean throwRuntime;

        @Override
        public void report(String stage, String operation, boolean committed, long version, Throwable failure) {
            values.add(new Report(stage, operation, committed, version, failure));
            if (throwRuntime) {
                throw new IllegalStateException("injected reporter failure");
            }
        }
    }

    /**
     * close() is final upstream and sets its closed flag before this method can throw.
     */
    static final class CloseFaultChannel extends FileChannel {
        final FileChannel delegate;
        int closeAttempts;
        boolean failClose;

        CloseFaultChannel(FileChannel delegate, boolean failClose) {
            this.delegate = delegate;
            this.failClose = failClose;
        }

        @Override
        protected void implCloseChannel() throws IOException {
            closeAttempts++;
            if (failClose) {
                throw new IOException("delegate retirement remains unconfirmed");
            }
            delegate.close();
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            return delegate.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            return delegate.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            return delegate.write(srcs, offset, length);
        }

        @Override
        public long position() throws IOException {
            return delegate.position();
        }

        @Override
        public FileChannel position(long value) throws IOException {
            delegate.position(value);
            return this;
        }

        @Override
        public long size() throws IOException {
            return delegate.size();
        }

        @Override
        public FileChannel truncate(long size) throws IOException {
            delegate.truncate(size);
            return this;
        }

        @Override
        public void force(boolean metadata) throws IOException {
            delegate.force(metadata);
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
            return delegate.transferTo(position, count, target);
        }

        @Override
        public long transferFrom(ReadableByteChannel source, long position, long count) throws IOException {
            return delegate.transferFrom(source, position, count);
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return delegate.read(dst, position);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            return delegate.write(src, position);
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
            return delegate.map(mode, position, size);
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) throws IOException {
            return delegate.lock(position, size, shared);
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return delegate.tryLock(position, size, shared);
        }
    }
}
