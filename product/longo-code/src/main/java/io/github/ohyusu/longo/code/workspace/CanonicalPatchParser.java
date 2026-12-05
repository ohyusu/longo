package io.github.ohyusu.longo.code.workspace;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Strict server-side parser for the Provider-visible canonical patch grammar.
 *
 * <p>The grammar constrains syntax at generation time. This parser remains the
 * execution authority and deliberately performs an independent bounded parse
 * before any workspace path is resolved or journal is opened.</p>
 */
final class CanonicalPatchParser {
    static final String LARK_GRAMMAR =
            """
      start: begin_patch hunk+ end_patch
      begin_patch: "*** Begin Patch" LF
      end_patch: "*** End Patch" LF?

      hunk: add_hunk | delete_hunk | update_hunk
      add_hunk: "*** Add File: " filename LF add_line+
      delete_hunk: "*** Delete File: " filename LF
      update_hunk: "*** Update File: " filename LF change_move? change?

      filename: /(.+)/
      add_line: "+" /(.*)/ LF -> line

      change_move: "*** Move to: " filename LF
      change: (change_context | change_line)+ eof_line?
      change_context: ("@@" | "@@ " /(.+)/) LF
      change_line: ("+" | "-" | " ") /(.*)/ LF
      eof_line: "*** End of File" LF

      %import common.LF
      """;
    private static final String BEGIN = "*** Begin Patch";
    private static final String END = "*** End Patch";
    private static final String ADD = "*** Add File: ";
    private static final String DELETE = "*** Delete File: ";
    private static final String UPDATE = "*** Update File: ";
    private static final String MOVE = "*** Move to: ";
    private static final String END_OF_FILE = "*** End of File";
    private static final int MAX_ACTIONS = 16;
    private static final int MAX_CHUNKS_PER_ACTION = 128;

    private CanonicalPatchParser() {
    }

    static List<Action> parse(String patch) {
        if (patch == null || patch.isEmpty()) {
            throw new IllegalArgumentException("Canonical patch must not be empty");
        }
        if (patch.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Canonical patch syntax must use LF line endings");
        }
        List<String> lines = new ArrayList<>(List.of(patch.split("\\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        if (lines.size() < 3 || !BEGIN.equals(lines.get(0))) {
            throw new IllegalArgumentException("Canonical patch must start with '*** Begin Patch'");
        }
        int endIndex = lines.size() - 1;
        if (!END.equals(lines.get(endIndex))) {
            throw new IllegalArgumentException("Canonical patch must end with '*** End Patch'");
        }

        List<Action> actions = new ArrayList<>();
        int index = 1;
        while (index < endIndex) {
            if (actions.size() >= MAX_ACTIONS) {
                throw new IllegalArgumentException("Canonical patch contains more than 16 file actions");
            }
            String header = lines.get(index++);
            if (header.startsWith(ADD)) {
                String path = path(header, ADD);
                List<String> content = new ArrayList<>();
                while (index < endIndex && !actionHeader(lines.get(index))) {
                    String line = lines.get(index++);
                    if (!line.startsWith("+")) {
                        throw invalidLine(index, "Add File content lines must start with '+'");
                    }
                    content.add(line.substring(1));
                }
                if (content.isEmpty()) {
                    throw new IllegalArgumentException("Add File requires at least one content line: " + path);
                }
                actions.add(
                        new Action(ActionType.ADD, path, Optional.empty(), Optional.of(joinFile(content)), List.of()));
                continue;
            }
            if (header.startsWith(DELETE)) {
                actions.add(
                        new Action(ActionType.DELETE, path(header, DELETE), Optional.empty(), Optional.empty(),
                                List.of()));
                continue;
            }
            if (!header.startsWith(UPDATE)) {
                throw invalidLine(index, "Expected Add File, Delete File, or Update File header");
            }

            String path = path(header, UPDATE);
            Optional<String> destination = Optional.empty();
            if (index < endIndex && lines.get(index).startsWith(MOVE)) {
                destination = Optional.of(path(lines.get(index++), MOVE));
            }
            List<Chunk> chunks = new ArrayList<>();
            MutableChunk current = null;
            while (index < endIndex && !actionHeader(lines.get(index))) {
                String line = lines.get(index++);
                if (line.equals("@@") || line.startsWith("@@ ")) {
                    if (current != null) {
                        chunks.add(current.freeze(path));
                        requireChunkLimit(chunks, path);
                    }
                    current = new MutableChunk(line.equals("@@") ? Optional.empty() : Optional.of(line.substring(3)));
                    continue;
                }
                if (line.equals(END_OF_FILE)) {
                    if (current == null) {
                        throw invalidLine(index, "End of File requires a preceding update chunk");
                    }
                    current.endOfFile = true;
                    if (index < endIndex && !actionHeader(lines.get(index))) {
                        throw invalidLine(index + 1, "End of File must terminate the current file action");
                    }
                    continue;
                }
                if (current == null) {
                    current = new MutableChunk(Optional.empty());
                }
                if (line.isEmpty() || (line.charAt(0) != ' ' && line.charAt(0) != '+' && line.charAt(0) != '-')) {
                    throw invalidLine(index, "Update lines must start with space, '+', or '-'");
                }
                String value = line.substring(1);
                switch (line.charAt(0)) {
                    case ' ' -> {
                        current.contextLines.add(new ContextLine(current.oldLines.size(), current.newLines.size()));
                        current.oldLines.add(value);
                        current.newLines.add(value);
                    }
                    case '-' -> {
                        current.oldLines.add(value);
                        current.changed = true;
                    }
                    case '+' -> {
                        current.newLines.add(value);
                        current.changed = true;
                    }
                    default -> throw new IllegalStateException("unreachable patch prefix");
                }
            }
            if (current != null) {
                chunks.add(current.freeze(path));
                requireChunkLimit(chunks, path);
            }
            if (chunks.isEmpty() && destination.isEmpty()) {
                throw new IllegalArgumentException("Update File requires a change or Move to action: " + path);
            }
            actions.add(new Action(ActionType.UPDATE, path, destination, Optional.empty(), List.copyOf(chunks)));
        }
        if (actions.isEmpty()) {
            throw new IllegalArgumentException("Canonical patch requires at least one file action");
        }
        return List.copyOf(actions);
    }

    private static void requireChunkLimit(List<Chunk> chunks, String path) {
        if (chunks.size() > MAX_CHUNKS_PER_ACTION) {
            throw new IllegalArgumentException("Canonical patch has more than 128 update chunks: " + path);
        }
    }

    private static String path(String header, String prefix) {
        String value = header.substring(prefix.length());
        if (value.isBlank() || value.length() > 4_096) {
            throw new IllegalArgumentException("Canonical patch path must contain 1-4096 non-blank characters");
        }
        return value;
    }

    private static boolean actionHeader(String line) {
        return line.startsWith(ADD) || line.startsWith(DELETE) || line.startsWith(UPDATE);
    }

    private static String joinFile(List<String> lines) {
        return String.join("\n", lines) + "\n";
    }

    private static IllegalArgumentException invalidLine(int oneBasedLine, String message) {
        return new IllegalArgumentException("Invalid canonical patch at line " + oneBasedLine + ": " + message);
    }

    enum ActionType {
        ADD,
        DELETE,
        UPDATE
    }

    record Action(ActionType type, String path, Optional<String> destination, Optional<String> content,
            List<Chunk> chunks) {}

    record Chunk(Optional<String> context, List<String> oldLines, List<String> newLines, List<ContextLine> contextLines,
            boolean endOfFile) {}

    record ContextLine(int oldIndex, int newIndex) {}

    private static final class MutableChunk {
        private final Optional<String> context;
        private final List<String> oldLines = new ArrayList<>();
        private final List<String> newLines = new ArrayList<>();
        private final List<ContextLine> contextLines = new ArrayList<>();
        private boolean changed;
        private boolean endOfFile;

        private MutableChunk(Optional<String> context) {
            this.context = context;
        }

        private Chunk freeze(String path) {
            if (!changed) {
                throw new IllegalArgumentException("Update chunk makes no change: " + path);
            }
            return new Chunk(context, List.copyOf(oldLines), List.copyOf(newLines), List.copyOf(contextLines), endOfFile);
        }
    }
}
