package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.time.Instant;
import java.util.Objects;

/** Exact owner-bound query passed to trusted source bindings; construction grants no permission. */
public record ContextRetrievalQuery(SessionRef session, CommandRef operation, IntentActor actor, String text,
        int maxItems, Instant deadline, CancellationToken cancellation) {
    /**
     * Validates an owner-bound query declaration without granting source or model authority.
     *
     * @param session original Session whose scope owns the operation
     * @param operation original operation command in the same scope
     * @param actor owner-supplied actor declaration, not authentication performed by this constructor
     * @param text nonblank query of at most 16384 UTF-16 code units
     * @param maxItems requested result count from one through 256
     * @param deadline original retrieval cutoff
     * @param cancellation original owner cancellation token
     * @throws IllegalArgumentException if scopes disagree or query bounds are invalid
     */
    public ContextRetrievalQuery {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(cancellation, "cancellation");
        if (!operation.scope().equals(session.scope())) throw new IllegalArgumentException("Query scope mismatch");
        if (text.isBlank() || text.length() > 16_384 || maxItems < 1 || maxItems > 256)
            throw new IllegalArgumentException("Context query bound");
    }

    @Override public String toString() { return "ContextRetrievalQuery[redacted]"; }
}
