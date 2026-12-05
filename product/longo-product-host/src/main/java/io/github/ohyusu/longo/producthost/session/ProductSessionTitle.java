package io.github.ohyusu.longo.producthost.session;

import java.util.regex.Matcher;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Display-safe, locale-neutral Product Session title normalization.
 */
public final class ProductSessionTitle {
    static final int MAX_TITLE_CHARACTERS = 160;
    static final int AUTOMATIC_MAX_CODE_POINTS = 36;
    private static final Pattern ANSI_OSC =
            Pattern.compile("""
            (?:\u001B\\]|\u009D)(?:(?!\u0007|\u001B\\\\)[\\s\\S])*(?:\u0007|\u001B\\\\|$)""");
    private static final Pattern ANSI_CSI = Pattern.compile("(?:\u001B\\[|\u009B)[0-?]*[ -/]*[@-~]");
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\u001B[@-_]");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern MARKDOWN_PREFIX =
            Pattern.compile("^(?:>\\s*)?(?:#{1,6}\\s+|[-*+]\\s+|\\d+[.)]\\s+|\\[[ xX]\\]\\s+)+");
    private static final Pattern GENERIC_LABEL = Pattern.compile("""
            ^(?:task|goal|request|prompt|objective|issue|my request|任务|目标|请求|需求|问题|我的请求)\\s*[:：-]?\\s*$""",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern GENERIC_LABEL_WITH_TEXT = Pattern.compile("""
            ^(?:task|goal|request|prompt|objective|issue|my request|任务|目标|请求|需求|问题|我的请求)\\s*[:：-]\\s*(.+)$""",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern MARKDOWN_RULE = Pattern.compile("^(?:[-*_]\\s*){3,}$");
    private static final Pattern MARKDOWN_FENCE = Pattern.compile("^`{3,}.*$|^~{3,}.*$");

    private ProductSessionTitle() {
    }

    /**
     * Derives an immediate deterministic title from canonical USER text.
     */
    public static String fallback(String input) {
        String safe = terminalSafe(Objects.requireNonNull(input, "input"), true);
        String fallback = "";
        boolean structuredPrefix = false;
        for (String rawLine : safe.split("\\R", -1)) {
            String line = normalizeLine(rawLine);
            if (line.isEmpty() || MARKDOWN_RULE.matcher(line).matches() || MARKDOWN_FENCE.matcher(line).matches()) {
                continue;
            }
            Matcher markdown = MARKDOWN_PREFIX.matcher(line);
            boolean marked = markdown.find();
            line = marked ? line.substring(markdown.end()).trim() : line;
            if (line.isEmpty() || GENERIC_LABEL.matcher(line).matches()) {
                structuredPrefix = true;
                continue;
            }
            Matcher labelled = GENERIC_LABEL_WITH_TEXT.matcher(line);
            if (labelled.matches()) {
                line = labelled.group(1).trim();
                structuredPrefix = true;
            }
            line = stripInlineMarkdown(line);
            if (!line.isEmpty()) {
                fallback = structuredPrefix || marked ? line : stripInlineMarkdown(normalizeLine(safe));
                break;
            }
        }
        if (fallback.isEmpty()) {
            fallback = stripInlineMarkdown(normalizeLine(safe));
        }
        return truncateCodePoints(fallback, AUTOMATIC_MAX_CODE_POINTS);
    }

    /**
     * Normalizes one model-derived title into the same short, single-line
     * navigation contract used by the immediate fallback.
     */
    public static String generated(String input) {
        String title = normalizeLine(terminalSafe(Objects.requireNonNull(input, "input"), false));
        title = stripEnvelope(title);
        title = title.replaceFirst("[\\s,.;:!?，。；：！？、]+$", "").trim();
        if (title.isEmpty()) {
            throw new IllegalArgumentException("Generated Session title must contain visible characters");
        }
        return truncateCodePoints(title, AUTOMATIC_MAX_CODE_POINTS);
    }

    /**
     * Normalizes a user rename without silently truncating their intent.
     */
    public static String user(String input) {
        String title = normalizeLine(terminalSafe(Objects.requireNonNull(input, "input"), false));
        if (title.isEmpty()) {
            throw new IllegalArgumentException("Session title must contain visible characters");
        }
        if (title.length() > MAX_TITLE_CHARACTERS) {
            throw new IllegalArgumentException("Session title must contain at most 160 characters");
        }
        return title;
    }

    private static String terminalSafe(String input, boolean preserveLines) {
        String withoutEscapes =
                ANSI_ESCAPE
            .matcher(ANSI_CSI.matcher(ANSI_OSC.matcher(input).replaceAll("")).replaceAll(""))
            .replaceAll("");
        StringBuilder result = new StringBuilder(withoutEscapes.length());
        withoutEscapes.codePoints().forEach(value -> {
            if (preserveLines && (value == '\n' || value == '\r')) {
                result.append('\n');
            } else if (value == '\t') {
                result.append(' ');
            } else if ((value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE)
                    || Character.isISOControl(value) || Character.getType(value) == Character.FORMAT
                    || Character.getType(value) == Character.LINE_SEPARATOR
                    || Character.getType(value) == Character.PARAGRAPH_SEPARATOR) {
                result.append(' ');
            } else {
                result.appendCodePoint(value);
            }
        });
        return result.toString();
    }

    private static String normalizeLine(String input) {
        return SPACE.matcher(input).replaceAll(" ").trim();
    }

    private static String stripInlineMarkdown(String input) {
        String value = input
            .replaceAll("`([^`]+)`", "$1")
            .replaceAll("\\*\\*([^*]+)\\*\\*", "$1")
            .replaceAll("__([^_]+)__", "$1")
            .replaceAll("~~([^~]+)~~", "$1")
            .trim();
        boolean changed;
        do {
            changed = false;
            for (String marker : new String[] {"`", "**", "__", "~~", "*", "_"}) {
                if (value.startsWith(marker) && value.endsWith(marker) && value.length() > marker.length() * 2) {
                    value = value.substring(marker.length(), value.length() - marker.length()).trim();
                    changed = true;
                }
            }
        } while (changed);
        return value;
    }

    private static String stripEnvelope(String input) {
        String value = input.trim();
        boolean changed;
        do {
            changed = false;
            for (String[] markers : new String[][] {{"\"", "\""}, {"'", "'"}, {"“", "”"},
                    {"‘", "’"}, {"`", "`"}}) {
                String start = markers[0];
                String end = markers[1];
                if (value.startsWith(start) && value.endsWith(end) && value.length() > start.length() + end.length()) {
                    value = value.substring(start.length(), value.length() - end.length()).trim();
                    changed = true;
                }
            }
        } while (changed);
        return value;
    }

    private static String truncateCodePoints(String input, int maximum) {
        int count = input.codePointCount(0, input.length());
        if (count <= maximum) {
            return input;
        }
        int end = input.offsetByCodePoints(0, maximum - 1);
        return input.substring(0, end).stripTrailing() + "…";
    }
}
