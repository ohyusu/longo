package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Durable Product sidecar for one model-generated, Provider-visible conversation compaction.
 * The canonical Session transcript remains lossless and append-only.
 */
public record ProductConversationCompactionState(int formatVersion, long revision, int sourceMessageCount,
        String sourceSha256, List<String> omittedMessageIds, String summary, long sourceTokens, long projectedTokens) {
    public static final int CURRENT_FORMAT_VERSION = 2;
    public static final int MAX_OMITTED_MESSAGES = 65_536;
    public static final int MAX_SUMMARY_CHARACTERS = 65_536;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public ProductConversationCompactionState {
        if (formatVersion != 1 && formatVersion != CURRENT_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported conversation-compaction format");
        }
        if (revision < 1 || sourceMessageCount < 1 || sourceTokens < 1 || projectedTokens < 1
                || projectedTokens >= sourceTokens) {
            throw new IllegalArgumentException("Conversation-compaction counters are invalid");
        }
        sourceSha256 = Objects.requireNonNull(sourceSha256, "sourceSha256");
        if (!SHA256.matcher(sourceSha256).matches()) {
            throw new IllegalArgumentException("sourceSha256 must be lowercase SHA-256");
        }
        omittedMessageIds = List.copyOf(Objects.requireNonNull(omittedMessageIds, "omittedMessageIds"));
        if (omittedMessageIds.isEmpty() || omittedMessageIds.size() > MAX_OMITTED_MESSAGES) {
            throw new IllegalArgumentException("omittedMessageIds is outside its bounded range");
        }
        Set<String> distinct = new HashSet<>();
        for (String id : omittedMessageIds) {
            String exact = Objects.requireNonNull(id, "omittedMessageIds element");
            MessageId.of(exact);
            if (!distinct.add(exact)) {
                throw new IllegalArgumentException("omittedMessageIds must be unique");
            }
        }
        summary = Objects.requireNonNull(summary, "summary");
        if (summary.isBlank() || summary.length() > MAX_SUMMARY_CHARACTERS) {
            throw new IllegalArgumentException("summary is outside its bounded range");
        }
    }
}
