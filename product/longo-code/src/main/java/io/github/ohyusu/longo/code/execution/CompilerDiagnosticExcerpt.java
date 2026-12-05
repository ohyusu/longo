package io.github.ohyusu.longo.code.execution;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Pattern;

/** A bounded excerpt of the first Java compiler diagnostic that falls between the head and tail. */
final class CompilerDiagnosticExcerpt {
    private static final int LINE_BYTES = 1_024;
    private static final int CONTEXT_LINES = 2;
    private static final Pattern ANSI = Pattern.compile("\u001b(?:\\[[0-?]*[ -/]*[@-~]|\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\))");
    private static final Pattern JAVAC = Pattern.compile(
            "\\.java:[0-9]{1,10}:(?:[0-9]{1,10}:)?\\s*(?:(?:error|错误|錯誤|エラー)\\s*[:：]|compiler\\.err\\.)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MAVEN = Pattern.compile("\\.java:\\[[0-9]{1,10}(?:,[0-9]{1,10})?\\]");

    private final int headBytes;
    private final byte[] line = new byte[LINE_BYTES];
    private final StringBuilder excerpt = new StringBuilder();
    private long position;
    private long lineStart;
    private long diagnosticStart = -1;
    private int used;
    private int lines;
    private boolean done;

    CompilerDiagnosticExcerpt(int headBytes) {
        this.headBytes = headBytes;
    }

    void append(byte[] input, int offset, int length) {
        int end = offset + length;
        while (!done && offset < end) {
            int newline = offset;
            while (newline < end && input[newline] != '\n') newline++;
            int copied = Math.min(line.length - used, newline - offset);
            System.arraycopy(input, offset, line, used, copied);
            used += copied;
            position += newline - offset;
            if (newline == end) return;
            finishLine();
            lineStart = ++position;
            used = 0;
            offset = newline + 1;
        }
    }

    String omittedBefore(long tailStart) {
        if (!done && used != 0) {
            finishLine();
            used = 0;
        }
        return diagnosticStart >= 0 && diagnosticStart < tailStart ? excerpt.toString() : "";
    }

    private void finishLine() {
        if (lineStart + used <= headBytes) return;
        // ASCII byte markers survive UTF-8 fragmentation. Most ordinary output needs no decoding.
        if (lines == 0 && !hasJavaLocation()) return;
        String text = position - lineStart > used
                ? CommandOutputPreview.decodePrefix(Arrays.copyOf(line, used))
                : new String(line, 0, used, StandardCharsets.UTF_8);
        text = ANSI.matcher(text).replaceAll("").stripTrailing();
        // Ignore other terminal control sequences. They may hide non-display parameters.
        if (text.isEmpty() || text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\t')) {
            if (lines != 0) done = true;
            return;
        }
        if (lines == 0) {
            if (!JAVAC.matcher(text).find() && !(text.contains("[ERROR]") && MAVEN.matcher(text).find())) return;
            diagnosticStart = lineStart;
        } else {
            if (!Character.isWhitespace(text.charAt(0)) && !text.startsWith("[ERROR]  ")) {
                done = true;
                return;
            }
            excerpt.append('\n');
        }
        excerpt.append(text);
        done = ++lines == CONTEXT_LINES + 1;
    }

    private boolean hasJavaLocation() {
        for (int i = 0; i + 4 < used; i++) {
            if (line[i] == 0x1b) return true;
            if (line[i] == '.' && line[i + 1] == 'j' && line[i + 2] == 'a' && line[i + 3] == 'v'
                    && line[i + 4] == 'a') return true;
        }
        return false;
    }
}
