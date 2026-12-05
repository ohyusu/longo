package io.github.ohyusu.longo.code.execution;

/** Text displayed in command progress must not carry terminal control sequences. */
final class CommandOutputText {
    private CommandOutputText() {}

    static String stripTerminalControls(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); ) {
            char current = value.charAt(index++);
            if (current == '\u001b') {
                if (index < value.length() && value.charAt(index) == '[') {
                    index++;
                    while (index < value.length()) {
                        char candidate = value.charAt(index++);
                        if (candidate >= '@' && candidate <= '~') {
                            break;
                        }
                    }
                } else if (index < value.length() && value.charAt(index) == ']') {
                    index++;
                    while (index < value.length()) {
                        char candidate = value.charAt(index++);
                        if (candidate == '\u0007') {
                            break;
                        }
                        if (candidate == '\u001b' && index < value.length() && value.charAt(index) == '\\') {
                            index++;
                            break;
                        }
                    }
                }
                continue;
            }
            if (current == '\r') {
                if (result.isEmpty() || result.charAt(result.length() - 1) != '\n') {
                    result.append('\n');
                }
            } else if (current == '\n' || current == '\t' || current >= ' ') {
                result.append(current);
            }
        }
        return result.toString().replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}&&[^\\n\\t]]", "");
    }
}
