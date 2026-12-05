package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.harness.context.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

class PostgresContextDisclosureTest {
    private final Instant now = Instant.parse("2026-10-28T01:00:00Z");
    private final AtomicBoolean sourceAllowed = new AtomicBoolean(true);
    private final AtomicBoolean documentAllowed = new AtomicBoolean(true);
    private final AtomicInteger reads = new AtomicInteger(), ranks = new AtomicInteger();
    private final ContextRetrievalQuery query = new ContextRetrievalQuery(SessionRef.of("scope", "session"),
            CommandRef.of("scope", "prepare"), new IntentActor("host", "owner", ActorKind.HUMAN), "query", 4,
            now.plusSeconds(60), () -> false);

    private ContextRetrievalBinding binding(String generation) {
        return new ContextRetrievalBinding("source", generation, q -> sourceAllowed.get(), q -> {
            reads.incrementAndGet(); return CompletableFuture.completedFuture(List.of(
                    new ContextRetrievedDocument("document", "revision", "retained text", Optional.of(now.plusSeconds(120)))));
        }, (q, doc) -> documentAllowed.get(), (q, doc) -> { ranks.incrementAndGet(); return 1; });
    }
    private byte[] retained(ContextRetrievalBinding source) {
        return ContextRetrieval.prepare(query, List.of(source), 8, 8192, Clock.fixed(now, ZoneOffset.UTC))
                .toCompletableFuture().join().content().bytes();
    }
    @Test void currentReadRechecksSourceAndDocumentWithoutReadingOrRankingAgain() {
        var source = binding("one"); byte[] bytes = retained(source);
        assertTrue(PostgresSessionContextViews.documentsCurrent(bytes, query, List.of(source), now));
        documentAllowed.set(false);
        assertFalse(PostgresSessionContextViews.documentsCurrent(bytes, query, List.of(source), now));
        documentAllowed.set(true); sourceAllowed.set(false);
        assertFalse(PostgresSessionContextViews.documentsCurrent(bytes, query, List.of(source), now));
        assertEquals(1, reads.get()); assertEquals(1, ranks.get());
    }
    @Test void replacementBindingDoesNotAuthorizeOriginalSourceRevision() {
        byte[] bytes = retained(binding("one"));
        assertFalse(PostgresSessionContextViews.documentsCurrent(bytes, query, List.of(binding("two")), now));
        assertEquals(1, reads.get()); assertEquals(1, ranks.get());
    }
    @Test void documentExpiryUsesCurrentReadTimeWithoutRefreshingOriginalWindow() {
        var source = binding("one"); byte[] bytes = retained(source);
        assertFalse(PostgresSessionContextViews.documentsCurrent(bytes, query, List.of(source), now.plusSeconds(120)));
        assertEquals(1, reads.get()); assertEquals(1, ranks.get());
    }
}
