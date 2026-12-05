package io.github.ohyusu.longo.appserver.session;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Bounded exact matches from the Java-authoritative local task directory.
 */
public record CodeProjectTaskSearchResult(List<CodeProjectTaskMatch> matches, int totalMatches, boolean truncated) {
    public CodeProjectTaskSearchResult {
        matches = List.copyOf(Objects.requireNonNull(matches, "matches"));
        if (matches.size() > 100 || matches.stream().anyMatch(Objects::isNull) || totalMatches < matches.size()
                || totalMatches > 20_000 || truncated != (totalMatches > matches.size())) {
            throw new IllegalArgumentException("project task search result is internally inconsistent");
        }
        HashSet<String> identities = new HashSet<>();
        for (CodeProjectTaskMatch match : matches) {
            if (!identities.add(match.workspacePath() + "\n" + match.session().sessionId().value())) {
                throw new IllegalArgumentException("project task search matches must be unique");
            }
        }
    }
}
