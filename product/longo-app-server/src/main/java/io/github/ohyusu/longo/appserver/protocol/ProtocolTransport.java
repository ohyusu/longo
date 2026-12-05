package io.github.ohyusu.longo.appserver.protocol;

import java.util.Arrays;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Bounded JSONL input and one-writer backpressure boundary.
 */
public final class ProtocolTransport {
    private ProtocolTransport() {
    }

    public static final class Reader implements AutoCloseable {
        private final InputStream input;

        public Reader(InputStream input) {
            this.input = new BufferedInputStream(Objects.requireNonNull(input, "input"), 8_192);
        }

        public Frame next() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(4_096);
            boolean tooLarge = false;
            boolean observed = false;
            while (true) {
                int value = input.read();
                if (value < 0) {
                    if (!observed) {
                        return null;
                    }
                    break;
                }
                observed = true;
                if (value == '\n') {
                    break;
                }
                if (!tooLarge) {
                    if (bytes.size() >= AppProtocolLimits.MAX_FRAME_BYTES) {
                        tooLarge = true;
                    } else {
                        bytes.write(value);
                    }
                }
            }
            byte[] frame = bytes.toByteArray();
            if (!tooLarge && frame.length > 0 && frame[frame.length - 1] == '\r') {
                frame = Arrays.copyOf(frame, frame.length - 1);
            }
            return new Frame(frame, tooLarge);
        }

        @Override
        public void close() throws IOException {
            input.close();
        }
    }

    public record Frame(byte[] bytes, boolean tooLarge) {
        public Frame {
            bytes = Objects.requireNonNull(bytes, "bytes").clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    public static final class Writer implements AutoCloseable {
        private static final int MAX_PENDING_FRAMES = 128;
        private static final long MAX_PENDING_BYTES = 4L * 1_024 * 1_024;
        private static final long MAX_QUEUE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
        private static final long CLOSE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
        private final OutputStream output;
        private final Consumer<IOException> failureHandler;
        private final long queueWaitNanos;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private final ArrayDeque<Outbound> queue = new ArrayDeque<>();
        private final Thread worker;
        private final ThreadPoolExecutor afterWrites;
        private volatile Thread afterWriteWorker;
        private long pendingBytes;
        private int pendingFrames;
        private boolean closing;
        private IOException failure;

        public Writer(OutputStream output, Consumer<IOException> failureHandler) {
            this(output, failureHandler, MAX_QUEUE_WAIT_NANOS);
        }

        Writer(OutputStream output, Consumer<IOException> failureHandler, long queueWaitNanos) {
            this.output = Objects.requireNonNull(output, "output");
            this.failureHandler = Objects.requireNonNull(failureHandler, "failureHandler");
            if (queueWaitNanos < 1L) {
                throw new IllegalArgumentException("queueWaitNanos must be positive");
            }
            this.queueWaitNanos = queueWaitNanos;
            this.afterWrites = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(MAX_PENDING_FRAMES), task -> {
                Thread thread = new Thread(task, "longo-app-protocol-after-write");
                thread.setDaemon(true);
                afterWriteWorker = thread;
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
            this.worker = new Thread(this::writeLoop, "longo-app-protocol-writer");
            this.worker.setDaemon(true);
            this.worker.start();
        }

        public void send(byte[] frame) {
            enqueue(frame, null);
        }

        /**
         * Queues one frame and a FIFO continuation after its physical flush.
         * Continuations run off the sole I/O consumer so they may produce more
         * frames without preventing that consumer from releasing capacity.
         */
        public void send(byte[] frame, Runnable afterWrite) {
            enqueue(frame, Objects.requireNonNull(afterWrite, "afterWrite"));
        }

        /**
         * Transfers a frame to the bounded Writer and runs transport bookkeeping before output can become visible.
         * The acceptance callback runs under the queue lock: it must be short, perform no I/O, and never call Writer.
         * The original afterWrite action still runs independently after physical flush.
         */
        public void send(byte[] frame, Runnable afterWrite, Runnable onAccepted) {
            enqueue(frame, Objects.requireNonNull(afterWrite, "afterWrite"),
                    Objects.requireNonNull(onAccepted, "onAccepted"));
        }

        private void enqueue(byte[] frame, Runnable afterWrite) {
            enqueue(frame, afterWrite, null);
        }

        private void enqueue(byte[] frame, Runnable afterWrite, Runnable onAccepted) {
            byte[] owned = Objects.requireNonNull(frame, "frame").clone();
            if (owned.length > AppProtocolLimits.MAX_FRAME_BYTES) {
                throw new IllegalArgumentException("Protocol frame exceeds the configured byte limit");
            }
            IOException publicationFailure = null;
            boolean notifyFailure = false;
            lock.lock();
            try {
                long remaining = queueWaitNanos;
                while (!closing && failure == null
                        && (pendingFrames >= MAX_PENDING_FRAMES || pendingBytes + owned.length > MAX_PENDING_BYTES)) {
                    if (remaining <= 0L) {
                        publicationFailure = new IOException("Protocol output queue did not drain before send deadline");
                        notifyFailure = failLocked(publicationFailure);
                        break;
                    }
                    try {
                        remaining = changed.awaitNanos(remaining);
                    } catch (InterruptedException stop) {
                        Thread.currentThread().interrupt();
                        throw new TransportClosedException("Interrupted while waiting for protocol output", stop);
                    }
                }
                if (publicationFailure != null) {
                    throw new TransportClosedException("Protocol output backpressure deadline exceeded", publicationFailure);
                }
                if (failure != null) {
                    throw new TransportClosedException("Protocol output failed", failure);
                }
                if (closing) {
                    throw new TransportClosedException("Protocol output is closing");
                }
                queue.addLast(new Outbound(owned, afterWrite));
                pendingFrames++;
                pendingBytes += owned.length;
                if (onAccepted != null) {
                    try {
                        // The I/O consumer cannot observe this frame until bookkeeping releases the queue lock.
                        onAccepted.run();
                    } catch (RuntimeException | Error handoffFailure) {
                        publicationFailure = new IOException("Protocol response handoff failed", handoffFailure);
                        notifyFailure = failLocked(publicationFailure);
                        throw new TransportClosedException("Protocol response handoff failed", handoffFailure);
                    }
                }
                changed.signalAll();
            } finally {
                lock.unlock();
                if (notifyFailure) {
                    notifyFailure(publicationFailure);
                }
            }
        }

        private void writeLoop() {
            try {
                while (true) {
                    Outbound outbound;
                    lock.lock();
                    try {
                        while (queue.isEmpty() && !closing) {
                            changed.await();
                        }
                        if (queue.isEmpty()) {
                            return;
                        }
                        outbound = queue.removeFirst();
                    } finally {
                        lock.unlock();
                    }
                    output.write(outbound.bytes());
                    output.write('\n');
                    output.flush();
                    lock.lock();
                    try {
                        if (failure != null) {
                            return;
                        }
                        pendingFrames--;
                        pendingBytes -= outbound.bytes().length;
                        changed.signalAll();
                    } finally {
                        lock.unlock();
                    }
                    dispatchAfterWrite(outbound.afterWrite());
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                fail(new IOException("Protocol writer was interrupted", interrupted));
            } catch (IOException outputFailure) {
                fail(outputFailure);
            } catch (RuntimeException | Error outputFailure) {
                fail(new IOException("Protocol output failed", outputFailure));
                throw outputFailure;
            } finally {
                afterWrites.shutdown();
            }
        }

        private void dispatchAfterWrite(Runnable continuation) {
            if (continuation == null) {
                return;
            }
            try {
                // Never retain the frame bytes in the continuation queue. The
                // completed write has already released its transport allowance.
                afterWrites.execute(() -> {
                    lock.lock();
                    try {
                        if (failure != null) {
                            return;
                        }
                    } finally {
                        lock.unlock();
                    }
                    try {
                        continuation.run();
                    } catch (RuntimeException | Error callbackFailure) {
                        fail(new IOException("Protocol post-write action failed", callbackFailure));
                        if (callbackFailure instanceof Error fatal) throw fatal;
                    }
                });
            } catch (RejectedExecutionException overloaded) {
                // A blocked continuation must not turn the completion path into
                // an unbounded queue or block the physical writer in turn.
                fail(new IOException("Protocol post-write action capacity was exhausted", overloaded));
            }
        }

        private void notifyFailure(IOException outputFailure) {
            afterWrites.shutdownNow();
            failureHandler.accept(outputFailure);
        }

        private void fail(IOException outputFailure) {
            boolean notify;
            lock.lock();
            try {
                notify = failLocked(outputFailure);
            } finally {
                lock.unlock();
            }
            if (notify) {
                notifyFailure(outputFailure);
            }
        }

        private boolean failLocked(IOException outputFailure) {
            boolean notify = false;
            if (failure == null) {
                failure = outputFailure;
                notify = true;
            }
            closing = true;
            queue.clear();
            pendingFrames = 0;
            pendingBytes = 0;
            changed.signalAll();
            return notify;
        }

        @Override
        public void close() {
            lock.lock();
            try {
                closing = true;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
            long deadline = System.nanoTime() + CLOSE_WAIT_NANOS;
            boolean interrupted = false;
            if (Thread.currentThread() != worker) {
                while (worker.isAlive() && System.nanoTime() < deadline) {
                    try {
                        long remaining = deadline - System.nanoTime();
                        worker.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
                    } catch (InterruptedException stop) {
                        interrupted = true;
                        break;
                    }
                }
                if (worker.isAlive()) {
                    fail(new IOException(interrupted ? "Interrupted while closing protocol output"
                            : "Protocol output did not drain before close deadline"));
                    worker.interrupt();
                }
            }
            // A normal close drains continuations for frames already flushed.
            // Failure already discarded them through the one disconnect owner.
            afterWrites.shutdown();
            if (Thread.currentThread() != afterWriteWorker && Thread.currentThread() != worker) {
                try {
                    long remaining = Math.max(0L, deadline - System.nanoTime());
                    if (!afterWrites.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                        fail(new IOException("Protocol post-write actions did not drain before close deadline"));
                    }
                } catch (InterruptedException stop) {
                    interrupted = true;
                    fail(new IOException("Interrupted while closing protocol post-write actions", stop));
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Outbound(byte[] bytes, Runnable afterWrite) {
        private Outbound {
            bytes = bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes;
        }
    }

    static final class TransportClosedException extends IllegalStateException {
        TransportClosedException(String message) {
            super(message);
        }

        TransportClosedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
