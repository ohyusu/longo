package io.github.ohyusu.longo.websearch;

import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;
import java.util.Objects;

/**
 * Cooperative execution boundary supplied to a web adapter.
 *
 * @param deadline absolute deadline the adapter must honor
 * @param cancellationToken cooperative cancellation signal
 */
public record WebSearchContext(Instant deadline, CancellationToken cancellationToken) {
    /**
     * Validates the execution boundary.
     *
     * @param deadline absolute deadline the adapter must honor
     * @param cancellationToken cooperative cancellation signal
     */
    public WebSearchContext {
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(cancellationToken, "cancellationToken");
    }
}
