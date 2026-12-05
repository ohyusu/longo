package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRef;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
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
        if (!truncated() && !captureIncomplete) {
            byte[] complete = new byte[headBytes.length + tailBytes.length];
            System.arraycopy(headBytes, 0, complete, 0, headBytes.length);
            System.arraycopy(tailBytes, 0, complete, headBytes.length, tailBytes.length);
            return new String(complete, StandardCharsets.UTF_8);
        }
        long omitted = Math.max(0, bytesAfterHead - tailSize);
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
        for (int trim = 0; trim <= Math.min(3, value.length); trim++) {
            try {
                return decode(value, 0, value.length - trim);
            } catch (CharacterCodingException ignored) {
                // A UTF-8 code point can span at most four bytes.
            }
        }
        return new String(value, StandardCharsets.UTF_8);
    }

    static String decodeSuffix(byte[] value) {
        for (int skip = 0; skip <= Math.min(3, value.length); skip++) {
            try {
                return decode(value, skip, value.length - skip);
            } catch (CharacterCodingException ignored) {
                // The ring may begin in the middle of one UTF-8 code point.
            }
        }
        return new String(value, StandardCharsets.UTF_8);
    }

    private static String decode(byte[] value, int offset, int length) throws CharacterCodingException {
        return StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(value, offset, length))
            .toString();
    }

}
