package io.github.ohyusu.longo.session.postgres;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import java.util.List;
import java.util.Optional;

/**
 * Shared bounded-read helpers for PostgreSQL store tests and probes.
 */
final class PostgresSessionTestPages {
    private PostgresSessionTestPages() {
    }

    static SessionPage load(PostgresSessionStore store, SessionId sessionId) {
        SessionPage page =
                store
            .page(SessionCursor.start(sessionId), SessionStore.MAX_PAGE_ENTRIES)
            .toCompletableFuture()
            .join();
        if (!page.complete()) {
            throw new IllegalStateException("test session exceeded one page");
        }
        return page;
    }

    static SessionPage page(SessionId sessionId, List<SessionEntry> entries) {
        long version = entries.size();
        SessionCursor cursor = new SessionCursor(sessionId, version, 1);
        return new SessionPage(new SessionHead(sessionId, version), cursor, entries, Optional.empty());
    }
}
