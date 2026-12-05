package io.github.ohyusu.longo.appserver.session;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One bounded local project entry derived from Java-owned Session metadata.
 */
public record CodeProjectSummary(String workspacePath, String name, Instant updatedAt,
        List<CodeSessionSummary> sessions) {
    public CodeProjectSummary {
        workspacePath = displayText(workspacePath, "workspacePath", 4_096);
        name = displayText(name, "name", 256);
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
        sessions = List.copyOf(Objects.requireNonNull(sessions, "sessions"));
        if (sessions.size() > 100 || sessions.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("sessions must contain at most 100 non-null entries");
        }
    }

    /**
     * Derives a display-safe local name without changing project identity.
     */
    public static String workspaceName(String workspacePath) {
        String normalized = displayText(workspacePath, "workspacePath", 4_096);
        String portable = normalized.replace('\\', '/');
        int separator = portable.lastIndexOf('/');
        String candidate =
                separator >= 0 && separator + 1 < portable.length() ? portable.substring(separator + 1) : normalized;
        return displayText(candidate, "name", 256);
    }

    private static String displayText(String value, String field, int maximum) {
        String result = Objects.requireNonNull(value, field).trim();
        if (result.isEmpty() || result.length() > maximum
                || result
                    .codePoints()
                    .anyMatch(codePoint -> Character.isISOControl(codePoint)
                            || Character.getType(codePoint) == Character.FORMAT)) {
            throw new IllegalArgumentException(field + " must be bounded and display-safe");
        }
        return result;
    }
}
