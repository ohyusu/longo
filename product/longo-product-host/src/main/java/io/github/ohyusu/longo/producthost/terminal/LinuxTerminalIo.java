package io.github.ohyusu.longo.producthost.terminal;

import com.pty4j.unix.UnixPtyProcess;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Owns cancellable Linux PTY input and output independently of Pty4J's blocking streams. */
record LinuxTerminalIo(InputStream output, OutputStream input) {
    private static final int F_DUPFD_CLOEXEC = 1030;
    private static final int F_GETFL = 3;
    private static final int F_SETFL = 4;
    private static final int O_NONBLOCK = 0x800;
    private static final int EINTR = 4;
    private static final int EIO = 5;
    private static final int EAGAIN = 11;
    private static final short POLLIN = 1;
    private static final short POLLOUT = 4;
    private static final int POLLERR = 8;
    private static final int POLLHUP = 16;
    private static final int POLLNVAL = 32;
    private static final LibC LIBC = Native.load("c", LibC.class);

    static LinuxTerminalIo open(UnixPtyProcess process, BooleanSupplier inputClosed) {
        int master = process.getPty().getMasterFD();
        // A duplicated descriptor shares file-status flags. Both I/O workers must
        // handle nonblocking operations; neither may read the other worker's fd.
        InputStream original = process.getInputStream();
        Input input = new Input(master, inputClosed);
        try {
            return new LinuxTerminalIo(new Output(master, original, process::isAlive), input);
        } catch (RuntimeException | Error failure) {
            input.close();
            throw failure;
        }
    }

    private static int duplicate(int master) {
        int fd = LIBC.fcntl(master, F_DUPFD_CLOEXEC, 0);
        if (fd < 0) {
            throw new IllegalStateException("Could not duplicate the terminal descriptor");
        }
        int flags = LIBC.fcntl(fd, F_GETFL, 0);
        if (flags < 0 || LIBC.fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) {
            LIBC.close(fd);
            throw new IllegalStateException("Could not configure nonblocking terminal I/O");
        }
        return fd;
    }

    private static int awaitReady(int fd, short events) throws IOException {
        // Linux struct pollfd: int fd, short events, short revents.
        try (Memory pollfd = new Memory(8)) {
            pollfd.clear();
            pollfd.setInt(0, fd);
            pollfd.setShort(4, events);
            int ready = LIBC.poll(pollfd, new NativeLong(1), 50);
            if (ready < 0 && Native.getLastError() != EINTR) {
                throw new IOException("Terminal readiness check failed");
            }
            return ready > 0 ? pollfd.getShort(6) : 0;
        }
    }

    private static final class Input extends OutputStream {
        private final BooleanSupplier inputClosed;
        private int fd;

        private Input(int master, BooleanSupplier inputClosed) {
            this.inputClosed = Objects.requireNonNull(inputClosed);
            fd = duplicate(master);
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
            if ((awaitReady(fd, POLLOUT) & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
                throw new IOException("Terminal input readiness check failed");
            }
        }

        @Override
        public void close() {
            if (fd >= 0) {
                LIBC.close(fd);
                fd = -1;
            }
        }
    }

    private static final class Output extends InputStream {
        private final InputStream original;
        private final BooleanSupplier processAlive;
        private int fd;

        private Output(int master, InputStream original, BooleanSupplier processAlive) {
            this.original = Objects.requireNonNull(original);
            this.processAlive = Objects.requireNonNull(processAlive);
            fd = duplicate(master);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) {
                return 0;
            }
            try (Memory buffer = new Memory(length)) {
                boolean exitObserved = false;
                while (fd >= 0) {
                    int count = LIBC.read(fd, buffer, new NativeLong(length)).intValue();
                    if (count > 0) {
                        buffer.read(0, bytes, offset, count);
                        return count;
                    }
                    if (count == 0) {
                        return -1;
                    }
                    int error = Native.getLastError();
                    if (error == EIO) {
                        // Linux PTY masters report EIO when the slave has hung up.
                        return -1;
                    }
                    if (error == EINTR) {
                        continue;
                    }
                    if (error != EAGAIN) {
                        throw new IOException("Terminal output read failed");
                    }
                    if (exitObserved) {
                        return -1;
                    }
                    if (!processAlive.getAsBoolean()) {
                        // Check once more after observing exit: the child's final
                        // write may have arrived between the read and that observation.
                        exitObserved = true;
                        continue;
                    }
                    int ready = awaitReady(fd, POLLIN);
                    if ((ready & POLLNVAL) != 0) {
                        throw new IOException("Terminal output descriptor is invalid");
                    }
                    if ((ready & POLLIN) == 0) {
                        if ((ready & POLLHUP) != 0) {
                            return -1;
                        }
                        if ((ready & POLLERR) != 0) {
                            throw new IOException("Terminal output readiness check failed");
                        }
                    }
                }
            }
            throw new IOException("Terminal output closed");
        }

        @Override
        public void close() throws IOException {
            if (fd >= 0) {
                LIBC.close(fd);
                fd = -1;
                original.close();
            }
        }
    }

    interface LibC extends Library {
        int fcntl(int fd, int command, int argument);
        NativeLong read(int fd, Pointer buffer, NativeLong length);
        NativeLong write(int fd, Pointer buffer, NativeLong length);
        int poll(Pointer descriptors, NativeLong count, int timeoutMillis);
        int close(int fd);
    }
}
