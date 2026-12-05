package io.github.ohyusu.longo.code.workspace;

import com.google.re2j.Pattern;

/**
 * Compiles the workspace glob language without backtracking or expanding brace products.
 *
 * <p>Patterns are case-sensitive and use '/' as the path separator. A single '*' or '?'
 * stays inside a path component; '**' may cross components, including line breaks.
 * Outside classes, backslash quotes the next character. Non-nested braces form alternatives (which may be
 * empty). Classes support literals, ascending ranges and a leading '!' for negation;
 * neither positive nor negative classes match '/'. Leading '^' is a literal.
 *
 * <p>The public Tools bound input to 1,024 characters. This parser emits only literals,
 * classes, uncounted wildcards and direct alternatives, so the compiled state count stays
 * linear in that bound. RE2/J visits each active state at most once per input character.
 */
final class WorkspaceGlob {
    private final String glob;
    private final StringBuilder regex = new StringBuilder();
    private int position;
    private boolean inAlternatives;

    private WorkspaceGlob(String glob) {
        this.glob = glob;
    }

    static Pattern compile(String glob) {
        return Pattern.compile(new WorkspaceGlob(glob).parse(), Pattern.DOTALL);
    }

    private String parse() {
        while (position < glob.length()) {
            int character = take();
            switch (character) {
                case '*' -> {
                    if (peek('*')) {
                        while (peek('*')) position++;
                        regex.append(".*");
                    } else {
                        regex.append("[^/]*");
                    }
                }
                case '?' -> regex.append("[^/]");
                case '\\' -> {
                    if (position == glob.length()) throw invalid("dangling escape");
                    literal(take());
                }
                case '[' -> characterClass();
                case '{' -> {
                    if (inAlternatives) throw invalid("nested alternatives");
                    inAlternatives = true;
                    regex.append("(?:");
                }
                case '}' -> {
                    if (inAlternatives) {
                        inAlternatives = false;
                        regex.append(')');
                    } else {
                        literal(character);
                    }
                }
                case ',' -> {
                    if (inAlternatives) regex.append('|');
                    else literal(character);
                }
                default -> literal(character);
            }
        }
        if (inAlternatives) throw invalid("unclosed alternatives");
        return regex.toString();
    }

    private void characterClass() {
        boolean negated = peek('!');
        if (negated) position++;
        regex.append(negated ? "[^/" : "[");
        boolean first = true;
        while (position < glob.length() && !peek(']')) {
            int start = take();
            if (start == '/') throw invalid("path separator in class");
            if (start == '-' && !first && !peek(']')) throw invalid("invalid range");
            int end = start;
            if (start != '-' && peek('-')
                    && position + 1 < glob.length() && glob.charAt(position + 1) != ']') {
                position++;
                end = take();
                if (end == '/' || end < start) throw invalid("invalid range");
            }
            if (negated || end < '/' || start > '/') {
                range(start, end);
            } else {
                // A range such as [.-0] also contains '/'; remove the separator
                // without requiring regex lookaround or class intersection.
                if (start < '/') range(start, '/' - 1);
                if (end > '/') range('/' + 1, end);
            }
            first = false;
        }
        if (first || !peek(']')) throw invalid("empty or unclosed class");
        position++;
        regex.append(']');
    }

    private void range(int start, int end) {
        literal(start);
        if (start != end) {
            regex.append('-');
            literal(end);
        }
    }

    private void literal(int character) {
        // Hex literals work both inside and outside classes and cannot introduce
        // regex syntax, including for backslashes, brackets or supplementary Unicode.
        regex.append("\\x{").append(Integer.toHexString(character)).append('}');
    }

    private int take() {
        int character = glob.codePointAt(position);
        position += Character.charCount(character);
        return character;
    }

    private boolean peek(char character) {
        return position < glob.length() && glob.charAt(position) == character;
    }

    private IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid glob at character " + position + ": " + reason);
    }
}
