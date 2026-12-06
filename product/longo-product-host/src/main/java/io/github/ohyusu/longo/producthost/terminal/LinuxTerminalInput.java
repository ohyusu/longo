package io.github.ohyusu.longo.producthost.terminal;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Cancellable writes to a Linux PTY, whose input queue can stay full after the child exits. */
final class LinuxTerminalInput extends OutputStream {
    private static final int F_DUPFD_CLOEXEC = 1030;
    private static final int F_GETFL = 3;
    private static final int F_SETFL = 4;
    private static final int O_NONBLOCK = 0x800;
    private static final int EINTR = 4;
    private static final int EAGAIN = 11;
    private static final short POLLOUT = 4;
    private static final int POLL_FAILURE = 8 | 16 | 32; // POLLERR, POLLHUP, POLLNVAL
    private static final LibC LIBC = Native.load("c", LibC.class);

    private final BooleanSupplier inputClosed;
    private int fd;

    LinuxTerminalInput(int masterFd, BooleanSupplier inputClosed) {
        this.inputClosed = inputClosed;
        // This worker owns its descriptor until its last write. The reader may close the original at any time.
        fd = LIBC.fcntl(masterFd, F_DUPFD_CLOEXEC, 0);
        if (fd < 0) {
            throw new IllegalStateException("Could not duplicate the terminal input descriptor");
        }
        int flags = LIBC.fcntl(fd, F_GETFL, 0);
        if (flags < 0 || LIBC.fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) {
            close();
            throw new IllegalStateException("Could not configure nonblocking terminal input");
        }
    }

    @Override
    public void write(int value) throws IOException {
        write(new byte[] {(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) {
            return;
        }
        try (Memory buffer = new Memory(length)) {
            buffer.write(0, bytes, offset, length);
            int sent = 0;
            while (sent < length) {
                if (fd < 0 || inputClosed.getAsBoolean()) {
                    throw new IOException("Terminal input closed");
                }
                int count = LIBC.write(fd, buffer.share(sent), new NativeLong(length - sent)).intValue();
                if (count > 0) {
                    sent += count;
                    continue;
                }
                int error = Native.getLastError();
                if (count < 0 && error == EAGAIN) {
                    awaitWritable();
                } else if (count == 0 || error != EINTR) {
                    throw new IOException("Terminal input write failed");
                }
            }
        }
    }

    private void awaitWritable() throws IOException {
        // Linux struct pollfd contains an int descriptor followed by two short event masks.
        try (Memory pollfd = new Memory(8)) {
            pollfd.clear();
            pollfd.setInt(0, fd);
            pollfd.setShort(4, POLLOUT);
            int ready = LIBC.poll(pollfd, new NativeLong(1), 50);
            if ((ready < 0 && Native.getLastError() != EINTR)
                    || (ready > 0 && (pollfd.getShort(6) & POLL_FAILURE) != 0)) {
                throw new IOException("Terminal input readiness check failed");
            }
        }
    }

    @Override
    public void close() {
        if (fd >= 0) {
            LIBC.close(fd);
            fd = -1;
        }
    }

    interface LibC extends Library {
        int fcntl(int fd, int command, int argument);
        NativeLong write(int fd, Pointer buffer, NativeLong length);
        int poll(Pointer descriptors, NativeLong count, int timeoutMillis);
        int close(int fd);
    }
}
