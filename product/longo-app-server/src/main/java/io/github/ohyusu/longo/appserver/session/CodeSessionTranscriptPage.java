package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One newest-window page from an immutable, display-safe Session snapshot.
 */
public record CodeSessionTranscriptPage(SessionId sessionId, long snapshotVersion, long beforeSequence,
        List<CodeSessionTranscriptItem> items, boolean hasMore, long nextBeforeSequence) {
    /**
     * Validates snapshot identity, ordering and backward-page continuation.
     */
    public CodeSessionTranscriptPage {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if (snapshotVersion < 0) {
            throw new IllegalArgumentException("snapshotVersion must be non-negative");
        }
        long completeSequence;
        try {
            completeSequence = Math.addExact(snapshotVersion, 1);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("snapshotVersion cannot be Long.MAX_VALUE", overflow);
        }
        if (beforeSequence < 1 || beforeSequence > completeSequence) {
            throw new IllegalArgumentException("beforeSequence must be within the snapshot");
        }
        items = List.copyOf(Objects.requireNonNull(items, "items"));
        if (items.size() > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_ITEMS) {
            throw new IllegalArgumentException("transcript page exceeds its item bound");
        }
        long previous = 0;
        int contentBytes = 0;
        int toolCalls = 0;
        Set<MessageIdKey> identities = new HashSet<>();
        for (CodeSessionTranscriptItem item : items) {
            Objects.requireNonNull(item, "items item");
            if (item.sequence() <= previous || item.sequence() >= beforeSequence
                    || !identities.add(new MessageIdKey(item.messageId().value()))) {
                throw new IllegalArgumentException("transcript items must be unique and ascending before the cursor");
            }
            contentBytes = Math.addExact(contentBytes, item.content().getBytes(StandardCharsets.UTF_8).length);
            toolCalls = Math.addExact(toolCalls, item.toolCalls().size());
            if (contentBytes > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_PAGE_BYTES) {
                throw new IllegalArgumentException("transcript page exceeds its content byte bound");
            }
            if (toolCalls > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_PAGE) {
                throw new IllegalArgumentException("transcript page exceeds its Tool identity bound");
            }
            previous = item.sequence();
        }
        if (hasMore) {
            if (items.isEmpty() || nextBeforeSequence != items.get(0).sequence()) {
                throw new IllegalArgumentException("a continued transcript page must point before its first item");
            }
        } else if (nextBeforeSequence != 0) {
            throw new IllegalArgumentException("a complete transcript page must use nextBeforeSequence zero");
        }
    }

    @Override
    public String toString() {
        return "CodeSessionTranscriptPage[sessionId=" + sessionId + ", snapshotVersion=" + snapshotVersion
                + ", beforeSequence=" + beforeSequence + ", items=" + items.size() + ", hasMore=" + hasMore + ']';
    }

    private record MessageIdKey(String value) {}
}
