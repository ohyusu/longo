package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Append-only, optimistic-concurrency journal for session message facts.
 */
public interface SessionStore {
    /**
     * Hard upper bound for one requested page.
     */
    int MAX_PAGE_ENTRIES = 100_000;

    /**
     * Loads the current committed journal head without materializing full
     * history. Stores should override this default when they have a cheaper
     * header lookup.
     *
     * @param sessionId session identity
     * @return current head stage
     */
    default CompletionStage<SessionHead> head(SessionId sessionId) {
        return page(SessionCursor.start(sessionId), 1).thenApply(SessionPage::head);
    }

    /**
     * Loads one bounded page from an immutable journal snapshot. An initial
     * {@link SessionCursor#start(SessionId)} selects the current head; returned
     * cursors remain bound to that version while concurrent appends continue.
     *
     * @param cursor initial or snapshot-bound cursor
     * @param maxEntries maximum entries to return in {@code [1, 100000]}
     * @return immutable journal page stage
     */
    CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries);

    /**
     * Atomically appends contiguous entries using optimistic concurrency.
     * Message identities must be unique within the target session, including
     * the existing journal and this batch. A duplicate is a zero-commit
     * {@link SessionAppendRejectedException} with reason
     * {@code session.duplicate-message-id}, even when the content is identical.
     * Different sessions may retain the same message identity. Implementations
     * compare exact message identities without text normalization or lossy
     * encoding and must not silently deduplicate a batch.
     *
     * <p>The caller must not modify the input list during this call. A successful
     * append retains its own list of immutable entries; subsequent changes to
     * the caller's list do not change committed history. An empty batch still
     * checks the expected version and does not create new facts.
     *
     * @param sessionId session identity
     * @param expectedVersion version observed by the caller
     * @param entries contiguous entries to append
     * @return bounded commit proof that does not contain prior history
     */
    CompletionStage<SessionCommit> append(SessionId sessionId, long expectedVersion, List<SessionEntry> entries);
}
