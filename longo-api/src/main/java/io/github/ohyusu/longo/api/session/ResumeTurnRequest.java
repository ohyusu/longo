package io.github.ohyusu.longo.api.session;

import java.util.Objects;

/**
 * Requests release of one exact USER pause cause, subject to its original actor
 * and current permission. Other causes and termination remain independent.
 *
 * @param causeRef exact USER pause cause to release, including its original Turn identity
 */
public record ResumeTurnRequest(PauseCauseRef causeRef) {
    /**
     * Retains the exact non-null cause reference without releasing it locally.
     *
     * @param causeRef exact USER pause cause to release, including its original Turn identity
     */
    public ResumeTurnRequest { Objects.requireNonNull(causeRef, "causeRef"); }
    @Override public String toString() { return "ResumeTurnRequest[redacted]"; }
}
