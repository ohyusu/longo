package io.github.ohyusu.longo.appserver.session;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * One bounded search across Java-owned local project task metadata.
 */
public record CodeProjectTaskSearchQuery(String query, int limit, boolean archived, Optional<String> workspacePath) {
    public CodeProjectTaskSearchQuery(String query, int limit, boolean archived) {
        this(query, limit, archived, Optional.empty());
    }

    public CodeProjectTaskSearchQuery {
        Objects.requireNonNull(workspacePath, "workspacePath");
        query = normalize(query);
        if (query.isEmpty() || query.length() > 160) {
            throw new IllegalArgumentException("query must contain between 1 and 160 display-safe characters");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be in [1, 100]");
        }
    }

    private static String normalize(String value) {
        String normalized = Normalizer
            .normalize(Objects.requireNonNull(value, "query"), Normalizer.Form.NFKC)
            .replaceAll("\\s+", " ")
            .trim()
            .toLowerCase(Locale.ROOT);
        if (normalized
            .codePoints()
            .anyMatch(codePoint -> Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT)) {
            throw new IllegalArgumentException("query must be display-safe");
        }
        return normalized;
    }
}
