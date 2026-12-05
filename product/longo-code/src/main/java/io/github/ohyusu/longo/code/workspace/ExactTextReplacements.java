package io.github.ohyusu.longo.code.workspace;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Resolves a closed batch of exact, non-overlapping text replacements against
 * one immutable document.
 */
final class ExactTextReplacements {
    private ExactTextReplacements() {
    }

    static String apply(String path, String original, List<Edit> edits) {
        String preferredSeparator = WorkspaceTextCodec.uniformLineSeparator(original);
        if (preferredSeparator.isEmpty()) {
            return applyLiteral(path, original, edits);
        }
        return applyLiteral(path, original,
                edits.stream().map(edit -> edit.forLineSeparator(preferredSeparator)).toList());
    }

    /**
     * Already materialized patch bytes must not pass through text-input normalization again.
     */
    static String applyLiteral(String path, String original, List<Edit> edits) {
        List<LocatedEdit> located = new ArrayList<>(edits.size());
        for (Edit edit : edits) {
            if (edit.oldText().isEmpty()) {
                if (!original.isEmpty() || edits.size() != 1) {
                    throw new IllegalArgumentException("Unanchored insertion is not unique in " + path);
                }
                located.add(new LocatedEdit(0, 0, edit.newText()));
                continue;
            }
            int first = original.indexOf(edit.oldText());
            if (first < 0) {
                throw new IllegalArgumentException("Replacement context was not found in " + path);
            }
            if (original.indexOf(edit.oldText(), first + 1) >= 0) {
                throw new IllegalArgumentException("Replacement context is not unique in " + path);
            }
            located.add(new LocatedEdit(first, first + edit.oldText().length(), edit.newText()));
        }
        located.sort(Comparator.comparingInt(LocatedEdit::start));
        for (int index = 1; index < located.size(); index++) {
            if (located.get(index).start() < located.get(index - 1).end()) {
                throw new IllegalArgumentException("Replacement contexts overlap in " + path);
            }
        }
        StringBuilder result = new StringBuilder(original);
        for (int index = located.size() - 1; index >= 0; index--) {
            LocatedEdit edit = located.get(index);
            result.replace(edit.start(), edit.end(), edit.newText());
        }
        return result.toString();
    }

    record Edit(String oldText, String newText) {
        Edit {
            Objects.requireNonNull(oldText, "oldText");
            Objects.requireNonNull(newText, "newText");
        }

        private Edit forLineSeparator(String separator) {
            // The other half of this CRLF stays in the file outside the matched span.
            if (separator.equals("\r\n") && (oldText.startsWith("\n") || oldText.endsWith("\r"))) {
                return this;
            }
            return new Edit(oldText, WorkspaceTextCodec.normalizeLineSeparators(newText, separator));
        }
    }

    private record LocatedEdit(int start, int end, String newText) {}
}
