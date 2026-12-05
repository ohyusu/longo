package io.github.ohyusu.longo.code.evidence;

import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A unified text patch shared by retained workspace evidence and original-base review.
 *
 * <p>Callers own content acquisition, bounds and retention. Physical LF terminators remain
 * part of each line so CRLF and an absent final LF cannot collapse into the same content.
 * File existence is supplied separately; a text patch does not invent file-mode evidence.</p>
 *
 * @param text complete patch text
 * @param additions number of added physical lines
 * @param deletions number of deleted physical lines
 */
public record CodeUnifiedPatch(String text, int additions, int deletions) {
    public CodeUnifiedPatch {
        Objects.requireNonNull(text, "text");
        if (text.isEmpty() || additions < 0 || deletions < 0) {
            throw new IllegalArgumentException("A text patch requires content and nonnegative line counts");
        }
    }

    /**
     * Splits exact text into physical lines, retaining each LF and any preceding CR.
     *
     * @param text exact decoded UTF-8 text
     * @return immutable lines, without a fictitious line after a final LF
     */
    public static List<String> lines(String text) {
        Objects.requireNonNull(text, "text");
        List<String> result = new ArrayList<>();
        int start = 0;
        int end;
        while ((end = text.indexOf('\n', start)) >= 0) {
            result.add(text.substring(start, end + 1));
            start = end + 1;
        }
        if (start < text.length()) {
            result.add(text.substring(start));
        }
        return List.copyOf(result);
    }

    /**
     * Formats a bounded text difference using physical lines from {@link #lines(String)}.
     *
     * @param path workspace-relative file path
     * @param before exact original physical lines
     * @param after exact current physical lines
     * @param beforeExists whether the original file exists
     * @param afterExists whether the current file exists
     * @return the patch, or empty when no text hunk exists, including an empty-file
     *         creation or deletion that requires separate existence evidence
     */
    public static Optional<CodeUnifiedPatch> between(String path, List<String> before, List<String> after,
            boolean beforeExists, boolean afterExists) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(before, "before");
        Objects.requireNonNull(after, "after");
        if ((!beforeExists && !before.isEmpty()) || (!afterExists && !after.isEmpty())) {
            throw new IllegalArgumentException("An absent file cannot contain text");
        }
        var delta = DiffUtils.diff(before, after);
        if (delta.getDeltas().isEmpty()) {
            return Optional.empty();
        }
        int additions = 0;
        int deletions = 0;
        for (var change : delta.getDeltas()) {
            additions = Math.addExact(additions, change.getTarget().size());
            deletions = Math.addExact(deletions, change.getSource().size());
        }
        var unified = UnifiedDiffUtils.generateUnifiedDiff(beforeExists ? quotePath("a/" + path) : null,
                afterExists ? quotePath("b/" + path) : null, before, delta, 3);
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < unified.size(); index++) {
            String line = unified.get(index);
            text.append(line);
            if (index < 2 || line.startsWith("@@ ")) {
                text.append('\n');
            } else if (!line.endsWith("\n")) {
                text.append("\n\\ No newline at end of file\n");
            }
        }
        return Optional.of(new CodeUnifiedPatch(text.toString(), additions, deletions));
    }

    private static String quotePath(String path) {
        byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
        boolean quote = false;
        for (byte value : bytes) {
            int character = Byte.toUnsignedInt(value);
            if (character <= 32 || character >= 127 || character == '"' || character == '\\') {
                quote = true;
                break;
            }
        }
        if (!quote) {
            return path;
        }
        StringBuilder result = new StringBuilder("\"");
        for (byte value : bytes) {
            int character = Byte.toUnsignedInt(value);
            if (character == '"' || character == '\\') {
                result.append('\\').append((char) character);
            } else if (character < 32 || character >= 127) {
                // Git paths use C-style octal UTF-8 bytes, not JSON Unicode escapes.
                result.append('\\')
                    .append((char) ('0' + (character >>> 6)))
                    .append((char) ('0' + ((character >>> 3) & 7)))
                    .append((char) ('0' + (character & 7)));
            } else {
                result.append((char) character);
            }
        }
        return result.append('"').toString();
    }
}
