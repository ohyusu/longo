package io.github.ohyusu.longo.producthost.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunLeaseReleaseTest {
    @TempDir
    Path root;

    @Test
    void failedReleaseAndFailedCloseKeepTheJvmFenceAndDoNotInventSuccessOnRetry() throws Exception {
        FailingChannel channel = new FailingChannel(true);
        channel.lock.failRelease = true;
        Path path = root.resolve("both-failed");
        Set<Path> fences = fences();
        fences.add(path);
        WorkspaceRunLeases.RunLease lease = lease(path, channel);
        try {
            assertThatThrownBy(lease::close).hasRootCauseMessage("fixture release failure");
            assertThat(lease.isReleased()).isFalse();
            assertThat(fences).contains(path);
            assertThat(channel.isOpen()).isFalse();
            assertThatThrownBy(lease::close).hasRootCauseMessage("fixture release failure");
            assertThat(lease.isReleased()).isFalse();
            assertThat(fences).contains(path);
            assertThat(channel.closeCalls).isEqualTo(1);
            channel.lock.failRelease = false;
            assertThatThrownBy(lease::close).hasRootCauseMessage("fixture channel close failure");
            assertThat(lease.isReleased()).isTrue();
            assertThat(fences).doesNotContain(path);
        } finally {
            fences.remove(path);
        }
    }

    @Test
    void successfulChannelCloseCanProveReleaseButTheOriginalReleaseFailureRemainsVisible() throws Exception {
        FailingChannel channel = new FailingChannel(false);
        channel.lock.failRelease = true;
        Path path = root.resolve("channel-fallback");
        Set<Path> fences = fences();
        fences.add(path);
        WorkspaceRunLeases.RunLease lease = lease(path, channel);
        try {
            assertThatThrownBy(lease::close).hasRootCauseMessage("fixture release failure");
            assertThat(lease.isReleased()).isTrue();
            assertThat(channel.lock.isValid()).isFalse();
            assertThat(fences).doesNotContain(path);
            lease.close();
            assertThat(channel.closeCalls).isEqualTo(1);
        } finally {
            fences.remove(path);
        }
    }

    @Test
    void explicitReleasePermitsReuseButDoesNotHideAChannelCloseFailure() throws Exception {
        FailingChannel channel = new FailingChannel(true);
        Path path = root.resolve("channel-failed");
        Set<Path> fences = fences();
        fences.add(path);
        WorkspaceRunLeases.RunLease lease = lease(path, channel);
        try {
            assertThatThrownBy(lease::close).hasRootCauseMessage("fixture channel close failure");
            assertThat(lease.isReleased()).isTrue();
            assertThat(fences).doesNotContain(path);
            // A new lease acquires the same workspace after the old lock was released.
            assertThat(fences.add(path)).isTrue();
            assertThatThrownBy(lease::close).hasRootCauseMessage("fixture channel close failure");
            assertThat(fences).contains(path);
            assertThat(channel.closeCalls).isEqualTo(1);
        } finally {
            fences.remove(path);
        }
    }

    @Test
    void closingTheRealOwningChannelInvalidatesItsFileLock() throws Exception {
        FileChannel channel =
                FileChannel.open(root.resolve("real-lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = channel.lock();
        assertThat(lock.isValid()).isTrue();
        channel.close();
        assertThat(lock.isValid()).isFalse();
    }

    private static WorkspaceRunLeases.RunLease lease(Path path, FailingChannel channel) throws Exception {
        var constructor =
                WorkspaceRunLeases.RunLease.class
            .getDeclaredConstructor(Path.class, FileChannel.class, FileLock.class);
        constructor.setAccessible(true);
        return constructor.newInstance(path, channel, channel.lock);
    }

    @SuppressWarnings("unchecked")
    private static Set<Path> fences() throws Exception {
        var field = WorkspaceRunLeases.class.getDeclaredField("JVM_WORKSPACE_RUNS");
        field.setAccessible(true);
        return (Set<Path>) field.get(null);
    }

    private static final class FailingChannel extends FileChannel {
        private final FixtureLock lock = new FixtureLock(this);
        private final boolean failClose;
        private int closeCalls;

        private FailingChannel(boolean failClose) {
            this.failClose = failClose;
        }

        @Override
        protected void implCloseChannel() throws IOException {
            closeCalls++;
            if (failClose) {
                throw new IOException("fixture channel close failure");
            }
            lock.valid = false;
        }

        @Override
        public int read(ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long read(ByteBuffer[] dst, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int write(ByteBuffer src) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long write(ByteBuffer[] src, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long position() {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileChannel position(long position) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long size() {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileChannel truncate(long size) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void force(boolean metadata) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long transferFrom(ReadableByteChannel src, long position, long count) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int read(ByteBuffer dst, long position) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int write(ByteBuffer src, long position) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FixtureLock extends FileLock {
        private boolean valid = true;
        private boolean failRelease;

        private FixtureLock(FileChannel channel) {
            super(channel, 0, 1, false);
        }

        @Override
        public boolean isValid() {
            return valid;
        }

        @Override
        public void release() throws IOException {
            if (failRelease) {
                throw new IOException("fixture release failure");
            }
            valid = false;
        }
    }
}
