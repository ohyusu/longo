package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Exact UTF-8 encoding/decoding, bounded line accounting and display windows for workspace tools.
 */
final class WorkspaceTextCodec {
    private static final int MAX_FILE_BYTES = 4 * 1_024 * 1_024;

    private WorkspaceTextCodec() {
    }

    static TextFile readText(Path file) throws IOException, CharacterCodingException {
        byte[] bytes = readFileBytes(file);
        return new TextFile(stripLeadingUtf8Bom(decodeUtf8(bytes)), CodeDigests.sha256(bytes));
    }

    static byte[] readFileBytes(Path file) throws IOException {
        byte[] bytes = readBoundedFileBytes(file);
        requireTextBytes(bytes);
        return bytes;
    }

    static byte[] readBoundedFileBytes(Path file) throws IOException {
        long size = Files.size(file);
        if (size > MAX_FILE_BYTES) {
            throw rejected(SearchSkip.OVERSIZED, file);
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw rejected(SearchSkip.OVERSIZED, file);
        }
        return bytes;
    }

    static void requireTextBytes(byte[] bytes) {
        if (bytes.length > MAX_FILE_BYTES) {
            throw rejected(SearchSkip.OVERSIZED, null);
        }
        for (byte value : bytes) {
            if (value == 0) {
                throw new TextFileRejectedException(SearchSkip.BINARY, "Binary files are not supported");
            }
        }
    }

    static byte[] encodeUtf8(String content) throws CharacterCodingException {
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(content));
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return bytes;
    }

    static String decodeUtf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString();
    }

    static boolean hasLeadingUtf8Bom(String content) {
        return !content.isEmpty() && content.charAt(0) == '\uFEFF';
    }

    static String stripLeadingUtf8Bom(String content) {
        return hasLeadingUtf8Bom(content) ? content.substring(1) : content;
    }

    static Window window(String content, int requestedStart, int maximumLines, int maximumBytes) {
        LineSelection selection = selectLines(content, requestedStart, maximumLines);
        String selected = selection.content();
        String bounded = utf8Prefix(selected, maximumBytes);
        boolean byteTruncated = bounded.length() < selected.length();
        int completeBreaks = completeLineBreaks(selected, bounded.length());
        boolean partialEndLine =
                byteTruncated && !bounded.isEmpty() && !endsAtCompleteLineBreak(selected, bounded.length());
        int end = selection.includedLines() == 0 || (byteTruncated && bounded.isEmpty())
                ? selection.startLine() - 1
                : byteTruncated
                ? selection.startLine() + completeBreaks - (partialEndLine ? 0 : 1)
                : selection.startLine() + selection.includedLines() - 1;
        boolean truncated = requestedStart > 1 || end < selection.totalLines() || byteTruncated;
        return new Window(selection.startLine(), end, selection.totalLines(), truncated, partialEndLine, bounded);
    }

    static LineEndingFacts lineEndingFacts(String content) {
        String first = null;
        boolean mixed = false;
        int lastDelimiterEnd = -1;
        for (int index = 0; index < content.length(); ) {
            int length = lineBreakLength(content, index);
            if (length == 0) {
                index++;
                continue;
            }
            String kind = lineEndingKind(content, index, length);
            if (first == null) {
                first = kind;
            } else if (!first.equals(kind)) {
                mixed = true;
            }
            index += length;
            lastDelimiterEnd = index;
        }
        return new LineEndingFacts(first == null ? "NONE" : mixed ? "MIXED" : first, mixed,
                lastDelimiterEnd == content.length() && !content.isEmpty());
    }

    /**
     * A uniform document supplies its convention for new lines. In a mixed
     * document a separator may be part of a field value or copied context.
     */
    static String uniformLineSeparator(String content) {
        String separator = "";
        for (int index = 0; index < content.length(); ) {
            int length = lineBreakLength(content, index);
            if (length == 0) {
                index++;
                continue;
            }
            if (separator.isEmpty()) {
                separator = content.substring(index, index + length);
            } else if (length != separator.length() || !content.startsWith(separator, index)) {
                return "";
            }
            index += length;
        }
        return separator;
    }

    /**
     * Converts only line separators in model-authored replacement text. An
     * empty preferred separator means the source document had no established
     * convention, so the replacement remains authoritative.
     */
    static String normalizeLineSeparators(String content, String preferred) {
        if (preferred.isEmpty()) {
            return content;
        }
        StringBuilder normalized = new StringBuilder(content.length());
        for (int index = 0; index < content.length(); ) {
            int length = lineBreakLength(content, index);
            if (length > 0) {
                normalized.append(preferred);
                index += length;
            } else {
                normalized.append(content.charAt(index++));
            }
        }
        return normalized.toString();
    }

    /** Show the first match with surrounding text and mark each omitted side. */
    static String matchSnippet(String line, int matchStart, int matchEnd, int maximum) {
        if (line.length() <= maximum) {
            return line;
        }
        int capacity = maximum - 2;
        int before = Math.max(0, capacity - (matchEnd - matchStart)) / 2;
        int suffixStart = line.length() - (maximum - 1);
        int start = Math.max(0, Math.min(matchStart - before, suffixStart));
        int end = start + capacity;
        if (start == 0 || start == suffixStart) {
            end++;
        }
        // The decoded file is valid UTF-8. Keep both halves of each displayed code point together.
        if (Character.isLowSurrogate(line.charAt(start))) {
            start++;
        }
        if (end < line.length() && Character.isLowSurrogate(line.charAt(end))) {
            end--;
        }
        return (start > 0 ? "…" : "") + line.substring(start, end) + (end < line.length() ? "…" : "");
    }

    private static LineSelection selectLines(String content, int requestedStart, int maximumLines) {
        if (content.isEmpty()) {
            return new LineSelection(1, 0, 0, "");
        }
        int line = 1;
        int lineStart = 0;
        int selectedStart = -1;
        int selectedEnd = -1;
        int included = 0;
        int index = 0;
        while (index < content.length()) {
            int breakLength = lineBreakLength(content, index);
            if (breakLength == 0) {
                index++;
                continue;
            }
            if (line >= requestedStart && included < maximumLines) {
                if (selectedStart < 0) {
                    selectedStart = lineStart;
                }
                selectedEnd = index;
                included++;
            }
            index += breakLength;
            lineStart = index;
            line++;
        }
        if (line >= requestedStart && included < maximumLines) {
            if (selectedStart < 0) {
                selectedStart = lineStart;
            }
            selectedEnd = content.length();
            included++;
        }
        int actualStart = selectedStart < 0 ? line + 1 : requestedStart;
        String selected = selectedStart < 0 ? "" : content.substring(selectedStart, selectedEnd);
        return new LineSelection(actualStart, line, included, selected);
    }

    private static int completeLineBreaks(String value, int end) {
        int result = 0;
        for (int index = 0; index < end; ) {
            int length = lineBreakLength(value, index);
            if (length > 0 && index + length <= end) {
                result++;
                index += length;
            } else {
                index++;
            }
        }
        return result;
    }

    private static boolean endsAtCompleteLineBreak(String value, int end) {
        if (end == 0) {
            return false;
        }
        char last = value.charAt(end - 1);
        return last == '\n' || last == '\u0085' || last == '\u2028' || last == '\u2029'
                || last == '\r' && (end == value.length() || value.charAt(end) != '\n');
    }

    static int lineBreakLength(String value, int index) {
        char current = value.charAt(index);
        if (current == '\r') {
            return index + 1 < value.length() && value.charAt(index + 1) == '\n' ? 2 : 1;
        }
        return current == '\n' || current == '\u0085' || current == '\u2028' || current == '\u2029' ? 1 : 0;
    }

    private static String lineEndingKind(String content, int index, int length) {
        return switch (content.charAt(index)) {
            case '\r' -> length == 2 ? "CRLF" : "CR";
            case '\n' -> "LF";
            case '\u0085' -> "NEL";
            case '\u2028' -> "LS";
            default -> "PS";
        };
    }

    private static String utf8Prefix(String value, int maximumBytes) {
        int end = 0;
        int bytes = 0;
        while (end < value.length()) {
            int codePoint = value.codePointAt(end);
            int encoded = codePoint <= 0x7f ? 1 : codePoint <= 0x7ff ? 2 : codePoint <= 0xffff ? 3 : 4;
            if (bytes + encoded > maximumBytes) {
                break;
            }
            bytes += encoded;
            end += Character.charCount(codePoint);
        }
        return value.substring(0, end);
    }

    private static TextFileRejectedException rejected(SearchSkip reason, Path file) {
        return new TextFileRejectedException(reason,
                "File exceeds the " + MAX_FILE_BYTES + " byte limit" + (file == null ? "" : ": " + file));
    }

    record TextFile(String content, String sha256) {}

    record Window(int startLine, int endLine, int totalLines, boolean truncated, boolean partialEndLine, String content) {}

    record LineEndingFacts(String kind, boolean mixed, boolean terminal) {}

    enum SearchSkip {
        BINARY,
        OVERSIZED,
        INVALID_UTF8,
        UNREADABLE
    }

    static final class TextFileRejectedException extends IllegalArgumentException {
        private final SearchSkip reason;

        TextFileRejectedException(SearchSkip reason, String message) {
            super(message);
            this.reason = reason;
        }

        SearchSkip reason() {
            return reason;
        }
    }

    private record LineSelection(int startLine, int totalLines, int includedLines, String content) {}
}
