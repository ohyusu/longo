package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Non-blocking producer, blocking consumer JSONL boundary with hard budgets.
 */
final class BoundedFrameInputStream extends InputStream {
    private static final int MAX_PENDING_FRAMES = 128;
    private static final long MAX_PENDING_BYTES = 4L * 1_024 * 1_024;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition available = lock.newCondition();
    private final ArrayDeque<byte[]> frames = new ArrayDeque<>();
    private byte[] current = new byte[0];
    private int offset;
    private long pendingBytes;
    private boolean closed;

    boolean offer(String payload, Runnable afterAccepted) {
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(afterAccepted, "afterAccepted");
        byte[] json = payload.getBytes(StandardCharsets.UTF_8);
        if (json.length < 1 || json.length > AppProtocolLimits.MAX_FRAME_BYTES) {
            return false;
        }
        byte[] frame = Arrays.copyOf(json, json.length + 1);
        frame[json.length] = '\n';
        lock.lock();
        try {
            if (closed || frames.size() >= MAX_PENDING_FRAMES || pendingBytes + frame.length > MAX_PENDING_BYTES) {
                return false;
            }
            frames.addLast(frame);
            pendingBytes += frame.length;
            // Keep the consumer behind this lock until the transport ack has
            // been sequenced. No App response can overtake its client_ack.
            afterAccepted.run();
            available.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] target, int targetOffset, int length) throws IOException {
        Objects.checkFromIndexSize(targetOffset, length, target.length);
        if (length == 0) {
            return 0;
        }
        lock.lock();
        try {
            while (offset >= current.length && frames.isEmpty() && !closed) {
                try {
                    available.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for App Protocol input", interrupted);
                }
            }
            if (offset >= current.length) {
                if (frames.isEmpty()) {
                    return -1;
                }
                current = frames.removeFirst();
                offset = 0;
                pendingBytes -= current.length;
            }
            int copied = Math.min(length, current.length - offset);
            System.arraycopy(current, offset, target, targetOffset, copied);
            offset += copied;
            return copied;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            frames.clear();
            pendingBytes = 0;
            available.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
