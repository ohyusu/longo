package io.github.ohyusu.longo.code.execution;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Bounded display tail. Decode and remove terminal controls before dropping the older text. */
final class CommandProgressTail {
    private enum State { TEXT, ESCAPE, INTERMEDIATE, CSI, OSC, CONTROL_STRING }

    // Keep incomplete UTF-8 and terminal state across capture chunks and progress snapshots.
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
    private final ByteBuffer input = ByteBuffer.allocate(1_024);
    private final CharBuffer decoded = CharBuffer.allocate(1_024);
    private final StringBuilder text;
    private final int maximumBytes;
    private State state = State.TEXT;
    private boolean stringEscape;
    private boolean carriageReturn;
    private int retainedBytes;
    private long totalBytes;
    private boolean discarded;
    private boolean finished;

    CommandProgressTail(int maximumBytes) {
        if (maximumBytes <= 0) throw new IllegalArgumentException("Display tail must have a positive byte budget");
        this.maximumBytes = maximumBytes;
        text = new StringBuilder(maximumBytes);
    }

    void append(byte[] value, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, value.length);
        if (finished) return;
        totalBytes += length;
        while (length > 0) {
            int copied = Math.min(length, input.remaining());
            input.put(value, offset, copied);
            offset += copied;
            length -= copied;
            input.flip();
            decode(false);
            input.compact();
        }
    }

    /** A real EOF is different from a snapshot between chunks or an incomplete capture. */
    void finish() {
        if (finished) return;
        finished = true;
        input.flip();
        decode(true);
        while (true) {
            CoderResult result = decoder.flush(decoded);
            drainDecoded();
            if (result.isUnderflow()) break;
            if (!result.isOverflow()) throw new IllegalStateException("Unexpected UTF-8 preview flush result");
        }
    }

    private void decode(boolean endOfInput) {
        while (true) {
            CoderResult result = decoder.decode(input, decoded, endOfInput);
            drainDecoded();
            if (result.isUnderflow()) break;
            if (!result.isOverflow()) throw new IllegalStateException("Unexpected UTF-8 preview decoder result");
        }
    }

    private void drainDecoded() {
        decoded.flip();
        for (int index = 0; index < decoded.limit();) {
            int codePoint = Character.codePointAt(decoded, index);
            accept(codePoint);
            index += Character.charCount(codePoint);
        }
        decoded.clear();
        trim();
    }

    long totalBytes() { return totalBytes; }

    boolean truncated() { return discarded || totalBytes > maximumBytes; }

    String render() { return text.toString(); }

    private void accept(int codePoint) {
        if (state == State.OSC || state == State.CONTROL_STRING) {
            // OSC accepts BEL as well as ST. Other control strings require ST or cancellation.
            if (codePoint == 0x9c || codePoint == 0x18 || codePoint == 0x1a
                    || state == State.OSC && codePoint == 0x07
                    || stringEscape && codePoint == '\\') {
                state = State.TEXT;
                stringEscape = false;
            } else {
                stringEscape = codePoint == 0x1b;
            }
            return;
        }
        if (codePoint == 0x1b) {
            state = State.ESCAPE;
            return;
        }
        if (codePoint == 0x18 || codePoint == 0x1a) {
            state = State.TEXT;
            return;
        }
        switch (state) {
            case ESCAPE -> {
                switch (codePoint) {
                    case '[' -> state = State.CSI;
                    case ']' -> state = State.OSC;
                    case 'P', 'X', '^', '_' -> state = State.CONTROL_STRING;
                    default -> {
                        if (codePoint >= 0x20 && codePoint <= 0x2f) state = State.INTERMEDIATE;
                        else if (codePoint >= 0x30 && codePoint <= 0x7e) state = State.TEXT;
                        else break;
                    }
                }
                if (state != State.ESCAPE) return;
                if (codePoint < 0x20 || codePoint == 0x7f) return;
                state = State.TEXT;
            }
            case INTERMEDIATE, CSI -> {
                int finalStart = state == State.CSI ? 0x40 : 0x30;
                if (codePoint >= finalStart && codePoint <= 0x7e) {
                    state = State.TEXT;
                    return;
                }
                if (codePoint < finalStart || codePoint == 0x7f) return;
                state = State.TEXT;
            }
            default -> { }
        }
        // Unicode C1 forms are decoded before interpretation, never mistaken for UTF-8 continuation bytes.
        switch (codePoint) {
            case 0x9b -> state = State.CSI;
            case 0x9d -> state = State.OSC;
            case 0x90, 0x98, 0x9e, 0x9f -> state = State.CONTROL_STRING;
            default -> appendDisplay(codePoint);
        }
    }

    private void appendDisplay(int codePoint) {
        if (codePoint == '\r') {
            appendCodePoint('\n');
            carriageReturn = true;
            return;
        }
        if (codePoint == '\n') {
            if (!carriageReturn) appendCodePoint('\n');
            carriageReturn = false;
            return;
        }
        int type = Character.getType(codePoint);
        if (codePoint != '\t' && (Character.isISOControl(codePoint) || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR)) return;
        carriageReturn = false;
        appendCodePoint(codePoint);
    }

    private void appendCodePoint(int codePoint) {
        text.appendCodePoint(codePoint);
        retainedBytes += utf8Bytes(codePoint);
    }

    private void trim() {
        int remove = 0;
        while (retainedBytes > maximumBytes) {
            int codePoint = text.codePointAt(remove);
            retainedBytes -= utf8Bytes(codePoint);
            remove += Character.charCount(codePoint);
        }
        if (remove > 0) {
            text.delete(0, remove);
            discarded = true;
        }
    }

    private static int utf8Bytes(int codePoint) {
        return codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
    }
}
