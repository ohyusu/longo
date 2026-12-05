package io.github.ohyusu.longo.session.file;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;

/**
 * One bounded physical record at a time; separators are charged exactly.
 */
final class SessionRecordReader {
    enum Separator {
        LF,
        CR,
        CRLF,
        EOF
    }

    record Record(byte[] bytes, Separator separator) {}

    private final InputStream source;
    private final long maximum;
    private final byte[] chunk = new byte[8192];
    private final MessageDigest digest = SessionStorageKey.sha256();
    private int position;
    private int available;
    private int pending = -1;
    private long bytesRead;
    private boolean eof;

    SessionRecordReader(InputStream source, long maximum) {
        this.source = Objects.requireNonNull(source, "source");
        if (maximum < 0 || maximum > 67_108_864) {
            throw new IllegalArgumentException("Invalid physical byte bound");
        }
        this.maximum = maximum;
    }

    Record next() throws IOException {
        byte[] bytes = new byte[(int) Math.min(256, maximum)];
        int size = 0;
        for (; ; ) {
            int value;
            if (pending >= 0) {
                value = pending;
                pending = -1;
            } else {
                value = read();
            }
            if (value < 0) {
                return size == 0 ? null : new Record(Arrays.copyOf(bytes, size), Separator.EOF);
            }
            if (value == '\n') {
                return new Record(Arrays.copyOf(bytes, size), Separator.LF);
            }
            if (value == '\r') {
                int next = read();
                if (next == '\n') {
                    return new Record(Arrays.copyOf(bytes, size), Separator.CRLF);
                }
                pending = next;
                return new Record(Arrays.copyOf(bytes, size), Separator.CR);
            }
            if (size == bytes.length) {
                int capacity = (int) Math.min(maximum, Math.max(1L, 2L * bytes.length));
                bytes = Arrays.copyOf(bytes, capacity);
            }
            bytes[size++] = (byte) value;
        }
    }

    long bytesRead() {
        return bytesRead;
    }

    byte[] digest() {
        return digest.digest();
    }

    private int read() throws IOException {
        if (position == available) {
            if (eof) {
                return -1;
            }
            int limit = (int) Math.min(chunk.length, maximum + 1 - bytesRead);
            int count = source.read(chunk, 0, limit);
            if (count < 0) {
                eof = true;
                return -1;
            }
            if (count == 0) {
                throw new IOException("Source made no progress");
            }
            bytesRead += count;
            if (bytesRead > maximum) {
                throw new FileSessionStoreException("session.too-large", "Session exceeds configured byte limit");
            }
            digest.update(chunk, 0, count);
            position = 0;
            available = count;
        }
        return chunk[position++] & 255;
    }
}
