package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.Objects;

/**
 * One atomically published, immutable-at-creation session branch.
 */
public record CodeSessionFork(SessionId sourceSessionId, SessionId targetSessionId, long sourceVersion, String provider,
        String model, String reasoningEffort, int maxOutputTokens, Instant createdAt) {
    /**
     * @param sourceSessionId committed source snapshot identity
     * @param targetSessionId newly published branch identity
     * @param sourceVersion exact committed source version copied
     * @param provider immutable target Provider identity
     * @param model immutable target model identity
     * @param reasoningEffort immutable target reasoning mode, or empty
     * @param maxOutputTokens immutable target output-token budget
     * @param createdAt branch publication time
     */
    public CodeSessionFork {
        sourceSessionId = Objects.requireNonNull(sourceSessionId, "sourceSessionId");
        targetSessionId = Objects.requireNonNull(targetSessionId, "targetSessionId");
        if (sourceSessionId.equals(targetSessionId)) {
            throw new IllegalArgumentException("source and target sessions must differ");
        }
        if (sourceVersion < 1) {
            throw new IllegalArgumentException("sourceVersion must be positive");
        }
        provider = displayText(provider, "provider", 64, false);
        model = displayText(model, "model", 256, false);
        reasoningEffort = displayText(reasoningEffort, "reasoningEffort", 64, true);
        if (maxOutputTokens < 1 || maxOutputTokens > 1_000_000) {
            throw new IllegalArgumentException("maxOutputTokens must be in [1, 1000000]");
        }
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    private static String displayText(String value, String name, int maximum, boolean optional) {
        String result = Objects.requireNonNull(value, name).trim();
        if ((!optional && result.isEmpty()) || result.length() > maximum
                || result
                    .codePoints()
                    .anyMatch(codePoint -> (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                            || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT)) {
            throw new IllegalArgumentException(name + " must be bounded and display-safe");
        }
        return result;
    }
}
