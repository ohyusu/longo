package io.github.ohyusu.longo.code.workspace;

import java.util.ArrayList;
import java.util.List;

/**
 * Resolves canonical apply-patch chunks against one immutable source document.
 */
final class CanonicalPatchMaterializer {
    private static final int MAX_CANDIDATES = 4_096;

    private CanonicalPatchMaterializer() {
    }

    static Document document(String content) {
        List<SourceLine> result = new ArrayList<>();
        int bodyStart = WorkspaceTextCodec.hasLeadingUtf8Bom(content) ? 1 : 0;
        int start = bodyStart;
        int index = bodyStart;
        while (index < content.length()) {
            int separatorStart = index;
            String separator = "";
            char current = content.charAt(index);
            if (current == '\r') {
                if (index + 1 < content.length() && content.charAt(index + 1) == '\n') {
                    separator = "\r\n";
                    index += 2;
                } else {
                    separator = "\r";
                    index++;
                }
            } else if (current == '\n' || current == '\u0085' || current == '\u2028' || current == '\u2029') {
                separator = String.valueOf(current);
                index++;
            } else {
                index++;
                continue;
            }
            result.add(new SourceLine(content.substring(start, separatorStart), separator, start, index));
            start = index;
        }
        if (start < content.length()) {
            result.add(new SourceLine(content.substring(start), "", start, content.length()));
        }
        return new Document(content, List.copyOf(result), bodyStart);
    }

    static MaterializedChunk materialize(String path, Document document, CanonicalPatchParser.Chunk chunk, int cursor) {
        List<SourceLine> lines = document.lines();
        if (chunk.oldLines().isEmpty() && chunk.context().isEmpty()) {
            if (document.content().length() != document.bodyStart()) {
                throw new IllegalArgumentException(
                        "Canonical patch insertion needs an exact anchor unless the file is empty: " + path);
            }
            StringBuilder replacement = new StringBuilder();
            replacement.append(document.content(), 0, document.bodyStart());
            appendLines(replacement, chunk.newLines(), "\n", !chunk.endOfFile());
            return new MaterializedChunk(document.content().substring(0, document.bodyStart()), replacement.toString(),
                    0);
        }
        List<ChunkLocation> candidates = locateChunks(lines, chunk, cursor);
        MaterializedChunk unique = null;
        for (ChunkLocation candidate : candidates) {
            int anchor = candidate.contextLine() >= 0 ? candidate.contextLine() : candidate.oldStart();
            int oldEnd = chunk.oldLines().isEmpty() ? anchor + 1 : candidate.oldEnd();
            int startOffset = lines.get(anchor).start();
            int endOffset = lines.get(oldEnd - 1).end();
            if (endOffset - startOffset > 1_048_576) {
                continue;
            }
            String oldText = document.content().substring(startOffset, endOffset);
            if (document.content().indexOf(oldText) != document.content().lastIndexOf(oldText)) {
                continue;
            }
            String newText = newText(document.content(), lines, chunk, candidate, anchor, oldEnd, oldText);
            if (newText.length() > 1_048_576) {
                throw new IllegalArgumentException("Canonical patch replacement exceeds 1048576 characters: " + path);
            }
            if (unique != null) {
                throw new IllegalArgumentException("Canonical patch context is ambiguous in " + path);
            }
            unique = new MaterializedChunk(oldText, newText, Math.max(oldEnd, candidate.oldEnd()));
        }
        if (unique == null) {
            throw new IllegalArgumentException("Canonical patch context was not found exactly and uniquely in " + path);
        }
        return unique;
    }

    private static List<ChunkLocation> locateChunks(List<SourceLine> lines, CanonicalPatchParser.Chunk chunk,
            int cursor) {
        List<ChunkLocation> result = new ArrayList<>();
        if (chunk.context().isPresent()) {
            List<Integer> contextStarts = matchingStarts(lines, cursor, List.of(chunk.context().orElseThrow()));
            List<Integer> oldStarts =
                    chunk.oldLines().isEmpty() ? List.of() : matchingStarts(lines, cursor, chunk.oldLines());
            for (int contextIndex : contextStarts) {
                if (chunk.oldLines().isEmpty()) {
                    if (!chunk.endOfFile() || contextIndex + 1 == lines.size()) {
                        addCandidate(result, new ChunkLocation(contextIndex, contextIndex + 1, contextIndex + 1));
                    }
                    continue;
                }
                for (int matchIndex = firstAtLeast(oldStarts, contextIndex + 1); matchIndex < oldStarts.size(); matchIndex++) {
                    int oldStart = oldStarts.get(matchIndex);
                    int oldEnd = oldStart + chunk.oldLines().size();
                    if (!chunk.endOfFile() || oldEnd == lines.size()) {
                        addCandidate(result, new ChunkLocation(contextIndex, oldStart, oldEnd));
                    }
                }
            }
            return result;
        }
        for (int oldStart : matchingStarts(lines, cursor, chunk.oldLines())) {
            int oldEnd = oldStart + chunk.oldLines().size();
            if (!chunk.endOfFile() || oldEnd == lines.size()) {
                addCandidate(result, new ChunkLocation(-1, oldStart, oldEnd));
            }
        }
        return result;
    }

    private static List<Integer> matchingStarts(List<SourceLine> lines, int cursor, List<String> expected) {
        List<Integer> starts = new ArrayList<>();
        for (int start = cursor; start <= lines.size() - expected.size(); start++) {
            if (matches(lines, start, expected)) {
                starts.add(start);
                requireBounded(starts.size());
            }
        }
        return starts;
    }

    private static int firstAtLeast(List<Integer> sorted, int target) {
        int low = 0;
        int high = sorted.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (sorted.get(middle) < target) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    private static void addCandidate(List<ChunkLocation> result, ChunkLocation candidate) {
        result.add(candidate);
        requireBounded(result.size());
    }

    private static void requireBounded(int count) {
        if (count > MAX_CANDIDATES) {
            throw new IllegalArgumentException(
                    "Canonical patch context is too repetitive; provide a more specific anchor");
        }
    }

    private static boolean matches(List<SourceLine> lines, int start, List<String> expected) {
        for (int index = 0; index < expected.size(); index++) {
            if (!lines.get(start + index).content().equals(expected.get(index))) {
                return false;
            }
        }
        return true;
    }

    private static String newText(String original, List<SourceLine> lines, CanonicalPatchParser.Chunk chunk,
            ChunkLocation location, int anchor, int oldEnd, String oldText) {
        String separator = preferredSeparator(lines, anchor, oldEnd);
        if (chunk.oldLines().isEmpty()) {
            StringBuilder inserted = new StringBuilder(oldText);
            if (!endsWithLineSeparator(oldText)) {
                inserted.append(separator);
            }
            appendLines(inserted, chunk.newLines(), separator,
                    !lines.get(oldEnd - 1).separator().isEmpty() || !chunk.endOfFile());
            return inserted.toString();
        }
        StringBuilder replacement = new StringBuilder();
        if (location.contextLine() >= 0) {
            replacement.append(original, lines.get(anchor).start(), lines.get(location.oldStart()).start());
        }
        int oldStart = location.oldStart();
        int newStart = 0;
        // Only explicit context is retained. Equal deleted/added text is still
        // an edit, not permission to infer another correspondence by diffing.
        for (CanonicalPatchParser.ContextLine context : chunk.contextLines()) {
            int oldContext = location.oldStart() + context.oldIndex();
            appendLines(replacement, chunk.newLines().subList(newStart, context.newIndex()),
                    preferredSeparator(lines, oldStart, oldContext), true);
            SourceLine retained = lines.get(oldContext);
            replacement.append(original, retained.start(), retained.end());
            if (retained.separator().isEmpty() && context.newIndex() + 1 < chunk.newLines().size()) {
                replacement.append(preferredSeparator(lines, oldContext, oldContext + 1));
            }
            oldStart = oldContext + 1;
            newStart = context.newIndex() + 1;
        }
        appendLines(replacement, chunk.newLines().subList(newStart, chunk.newLines().size()),
                preferredSeparator(lines, oldStart, oldEnd), !lines.get(oldEnd - 1).separator().isEmpty());
        return replacement.toString();
    }

    private static void appendLines(StringBuilder target, List<String> lines, String separator, boolean terminated) {
        for (int index = 0; index < lines.size(); index++) {
            if (index > 0) {
                target.append(separator);
            }
            target.append(lines.get(index));
        }
        if (terminated && !lines.isEmpty()) {
            target.append(separator);
        }
    }

    private static boolean endsWithLineSeparator(String value) {
        return value.endsWith("\n") || value.endsWith("\r") || value.endsWith("\u0085") || value.endsWith("\u2028")
                || value.endsWith("\u2029");
    }

    private static String preferredSeparator(List<SourceLine> lines, int start, int end) {
        for (int index = end - 1; index >= start; index--) {
            if (!lines.get(index).separator().isEmpty()) {
                return lines.get(index).separator();
            }
        }
        for (int index = start - 1; index >= 0; index--) {
            if (!lines.get(index).separator().isEmpty()) {
                return lines.get(index).separator();
            }
        }
        for (int index = end; index < lines.size(); index++) {
            if (!lines.get(index).separator().isEmpty()) {
                return lines.get(index).separator();
            }
        }
        return "\n";
    }

    record Document(String content, List<SourceLine> lines, int bodyStart) {}

    record MaterializedChunk(String oldText, String newText, int nextLine) {}

    private record SourceLine(String content, String separator, int start, int end) {}

    private record ChunkLocation(int contextLine, int oldStart, int oldEnd) {}
}
