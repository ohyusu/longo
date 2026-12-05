package io.github.ohyusu.longo.websearch.tool;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

final class Utf8EvidenceSlices {
    private Utf8EvidenceSlices() {
    }

    static Slice slice(String content, int offset, int maximum) {
        byte[] bytes = utf8(content);
        requireOffset(bytes, offset);
        int end = Math.min(bytes.length, Math.addExact(offset, maximum));
        while (end > offset && !boundary(bytes, end)) {
            end--;
        }
        if (end == offset && offset < bytes.length) {
            throw new IllegalArgumentException("maxBytes is too small for the next complete UTF-8 code point");
        }
        return new Slice(new String(bytes, offset, end - offset, StandardCharsets.UTF_8), bytes.length, offset, end,
                end < bytes.length);
    }

    static Match find(String content, String pattern, int offset, int maximum) {
        byte[] bytes = utf8(content);
        requireOffset(bytes, offset);
        byte[] query = utf8(pattern);
        int match = indexOf(bytes, query, offset);
        if (match < 0) {
            throw new IllegalArgumentException("No exact literal match exists at or after offsetBytes=" + offset);
        }
        return new Match(match, slice(content, match, maximum));
    }

    private static byte[] utf8(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("Evidence text must be representable as exact UTF-8", invalid);
        }
    }

    private static void requireOffset(byte[] bytes, int offset) {
        if (offset < 0 || offset > bytes.length || !boundary(bytes, offset)) {
            throw new IllegalArgumentException("offsetBytes must be a UTF-8 boundary between 0 and " + bytes.length);
        }
    }

    private static boolean boundary(byte[] bytes, int offset) {
        return offset == 0 || offset == bytes.length || (bytes[offset] & 0xc0) != 0x80;
    }

    private static int indexOf(byte[] source, byte[] query, int from) {
        if (query.length == 0) {
            return from;
        }
        int last = source.length - query.length;
        outer: for (int index = from; index <= last; index++) {
            for (int queryIndex = 0; queryIndex < query.length; queryIndex++) {
                if (source[index + queryIndex] != query[queryIndex]) {
                    continue outer;
                }
            }
            return index;
        }
        return -1;
    }

    record Slice(String content, int totalBytes, int offsetBytes, int nextOffsetBytes, boolean truncated) {}

    record Match(int matchOffsetBytes, Slice slice) {}
}
