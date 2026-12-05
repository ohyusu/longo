package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One bounded page from an immutable version of a session journal.
 *
 * @param head fixed journal head selected for this read
 * @param cursor snapshot-bound cursor used to produce this page
 * @param entries contiguous entries in this page
 * @param nextCursor next page cursor, or empty when the snapshot is complete
 */
public record SessionPage(SessionHead head, SessionCursor cursor, List<SessionEntry> entries,
        Optional<SessionCursor> nextCursor) {
    /**
     * Validates page identity, sequence continuity and completion evidence.
     *
     * @param head fixed journal head selected for this read
     * @param cursor snapshot-bound cursor used to produce this page
     * @param entries contiguous entries in this page
     * @param nextCursor next page cursor, or empty when the snapshot is complete
     */
    public SessionPage {
        head = Objects.requireNonNull(head, "head");
        cursor = Objects.requireNonNull(cursor, "cursor");
        Objects.requireNonNull(entries, "entries");
        if (entries.size() > SessionStore.MAX_PAGE_ENTRIES) {
            throw new IllegalArgumentException("entries must contain at most 100000 items");
        }
        entries = ApiValues.immutableList(entries, "entries");
        nextCursor = Objects.requireNonNull(nextCursor, "nextCursor");
        if (!cursor.bound()) {
            throw new IllegalArgumentException("page cursor must be snapshot-bound");
        }
        if (!head.sessionId().equals(cursor.sessionId()) || head.version() != cursor.snapshotVersion()) {
            throw new IllegalArgumentException("page head and cursor must identify the same snapshot");
        }
        long sequence = cursor.nextSequence();
        for (SessionEntry entry : entries) {
            if (entry.sequence() != sequence) {
                throw new IllegalArgumentException("page entries must be contiguous at sequence " + sequence);
            }
            sequence = increment(sequence);
        }
        long completeSequence = increment(head.version());
        if (nextCursor.isPresent()) {
            if (entries.isEmpty()) {
                throw new IllegalArgumentException("an incomplete page must advance the cursor");
            }
            SessionCursor next = nextCursor.orElseThrow();
            if (!next.sessionId().equals(head.sessionId()) || next.snapshotVersion() != head.version()
                    || next.nextSequence() != sequence || sequence >= completeSequence) {
                throw new IllegalArgumentException("next cursor must continue the same incomplete snapshot");
            }
        } else if (sequence != completeSequence) {
            throw new IllegalArgumentException("a page without a next cursor must complete the snapshot");
        }
    }

    /**
     * {@return whether this page completes the selected journal snapshot}
     */
    public boolean complete() {
        return nextCursor.isEmpty();
    }

    private static long increment(long value) {
        try {
            return Math.addExact(value, 1);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("session sequence overflowed", overflow);
        }
    }
}
