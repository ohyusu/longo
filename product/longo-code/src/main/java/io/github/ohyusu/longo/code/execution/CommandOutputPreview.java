package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRef;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Bounded head/tail presentation of captured output; never owns or settles a command. */
final class CommandOutputPreview {
    private final int headMaximum;
    private final CompilerDiagnosticExcerpt diagnostics;
    private final byte[] tail;
    private final ByteArrayOutputStream head;
    private int start;
    private int tailSize;
    private long bytesAfterHead;

    CommandOutputPreview(int headMaximum, int tailMaximum) {
        this.headMaximum = headMaximum;
        this.diagnostics = new CompilerDiagnosticExcerpt(headMaximum);
        this.head = new ByteArrayOutputStream(headMaximum);
        this.tail = new byte[tailMaximum];
    }

    synchronized void append(byte[] value, int offset, int length) {
        diagnostics.append(value, offset, length);
        int headWritable = Math.min(length, headMaximum - head.size());
        if (headWritable > 0) {
            head.write(value, offset, headWritable);
            offset += headWritable;
            length -= headWritable;
        }
        if (length == 0) {
            return;
        }
        bytesAfterHead += length;
        if (length >= tail.length) {
            System.arraycopy(value, offset + length - tail.length, tail, 0, tail.length);
            start = 0;
            tailSize = tail.length;
            return;
        }
        int overflow = Math.max(0, tailSize + length - tail.length);
        start = (start + overflow) % tail.length;
        tailSize -= overflow;
        int writeAt = (start + tailSize) % tail.length;
        int first = Math.min(length, tail.length - writeAt);
        System.arraycopy(value, offset, tail, writeAt, first);
        if (first < length) {
            System.arraycopy(value, offset + first, tail, 0, length - first);
        }
        tailSize += length;
    }

    synchronized String render(ArtifactRef artifact, boolean captureIncomplete) {
        byte[] headBytes = head.toByteArray();
        byte[] tailBytes = tailBytes();
        if (!truncated()) {
            // The head/tail split is internal, not an omission. Decode contiguous retained bytes together.
            byte[] complete = new byte[headBytes.length + tailBytes.length];
            System.arraycopy(headBytes, 0, complete, 0, headBytes.length);
            System.arraycopy(tailBytes, 0, complete, headBytes.length, tailBytes.length);
            String content = new String(complete, StandardCharsets.UTF_8);
            return captureIncomplete ? content + "\n... [capture incomplete; retained output: " + artifact.uri() + "] ...\n" : content;
        }
        int headEnd = completePrefixLength(headBytes);
        int tailStart = suffixStart(tailBytes);
        long omitted = bytesAfterHead - tailSize + headBytes.length - headEnd + tailStart;
        String marker = "\n... [" + omitted + " bytes omitted" + (captureIncomplete ? "; capture incomplete" : "")
                + "; full retained output: " + artifact.uri() + "] ...\n";
        return decodePrefix(headBytes) + marker + decodeSuffix(tailBytes);
    }

    synchronized String omittedCompilerDiagnostic() {
        return truncated() ? diagnostics.omittedBefore(headMaximum + bytesAfterHead - tailSize) : "";
    }

    synchronized boolean truncated() {
        return bytesAfterHead > tail.length;
    }

    private byte[] tailBytes() {
        byte[] result = new byte[tailSize];
        int first = Math.min(tailSize, tail.length - start);
        System.arraycopy(tail, start, result, 0, first);
        if (first < tailSize) {
            System.arraycopy(tail, 0, result, first, tailSize - first);
        }
        return result;
    }

    static String decodePrefix(byte[] value) {
        return new String(value, 0, completePrefixLength(value), StandardCharsets.UTF_8);
    }

    static String decodeSuffix(byte[] value) {
        int start = suffixStart(value);
        return new String(value, start, value.length - start, StandardCharsets.UTF_8);
    }

    // Remove only a plausible unfinished code point at the cut. Malformed interior bytes
    // must be replaced by the decoder, not cause otherwise valid text to be discarded.
    private static int completePrefixLength(byte[] value) {
        int end = value.length;
        if (end == 0) return 0;
        int start = end - 1;
        while (start >= 0 && end - start <= 3 && continuation(value[start])) start--;
        int available = end - start;
        if (start < 0 || available > 3) return end;
        int first = Byte.toUnsignedInt(value[start]);
        int expected = first >= 0xc2 && first <= 0xdf ? 2
                : first >= 0xe0 && first <= 0xef ? 3
                : first >= 0xf0 && first <= 0xf4 ? 4 : 0;
        if (expected <= available) return end;
        if (available > 1) {
            int second = Byte.toUnsignedInt(value[start + 1]);
            if (first == 0xe0 && second < 0xa0 || first == 0xed && second >= 0xa0
                    || first == 0xf0 && second < 0x90 || first == 0xf4 && second >= 0x90) return end;
        }
        return start;
    }

    private static int suffixStart(byte[] value) {
        int start = 0;
        while (start < Math.min(3, value.length) && continuation(value[start])) start++;
        return start;
    }

    private static boolean continuation(byte value) {
        return (value & 0xc0) == 0x80;
    }
}
