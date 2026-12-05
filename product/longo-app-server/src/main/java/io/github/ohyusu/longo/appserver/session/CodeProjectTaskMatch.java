package io.github.ohyusu.longo.appserver.session;

import java.util.Objects;

/**
 * One exact project and Session identity returned by Product task search.
 */
public record CodeProjectTaskMatch(String workspacePath, String projectName, CodeSessionSummary session) {
    public CodeProjectTaskMatch {
        workspacePath = Objects.requireNonNull(workspacePath, "workspacePath").trim();
        projectName = Objects.requireNonNull(projectName, "projectName").trim();
        session = Objects.requireNonNull(session, "session");
        if (workspacePath.isEmpty() || workspacePath.length() > 4_096 || projectName.isEmpty()
                || projectName.length() > 256 || workspacePath.codePoints().anyMatch(CodeProjectTaskMatch::unsafe)
                || projectName.codePoints().anyMatch(CodeProjectTaskMatch::unsafe)) {
            throw new IllegalArgumentException("project task match must be bounded and display-safe");
        }
    }

    private static boolean unsafe(int codePoint) {
        return Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT;
    }
}
