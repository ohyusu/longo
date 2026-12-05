package io.github.ohyusu.longo.api.model;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exact physical-attempt phase for one logical model call.
 *
 * <p>The Runtime does not infer Provider dispatch from an outer decorator
 * stage. A retry owner can publish the narrow facts it actually proves: no
 * attempt dispatched, one attempt in flight, or a known settlement between
 * attempts. Uninstrumented model adapters remain {@link Phase#UNREPORTED} and
 * retain the Runtime's conservative outcome classification.</p>
 */
public final class ModelCallOccurrence {
    /**
     * Physical-attempt phase visible to the Runtime.
     */
    public enum Phase {
        /**
         * No occurrence owner reported a physical-attempt fact.
         */
        UNREPORTED,
        /**
         * The owner proved that no physical attempt has been dispatched.
         */
        NOT_DISPATCHED,
        /**
         * One exact physical Provider attempt may be active.
         */
        IN_FLIGHT,
        /**
         * The previous attempt settled with a known outcome and retry has not dispatched.
         */
        BETWEEN_ATTEMPTS,
        /**
         * The logical call settled and every dispatched attempt has a known outcome.
         */
        SETTLED_KNOWN,
        /**
         * The logical call settled with an unknown Provider outcome.
         */
        SETTLED_UNKNOWN
    }

    /**
     * Identity of one physical attempt owned by the reporting decorator.
     *
     * @param number one-based physical-attempt number
     */
    public record Attempt(int number) {
        /**
         * Validates a positive physical-attempt number.
         *
         * @param number one-based physical-attempt number
         */
        public Attempt {
            if (number < 1) {
                throw new IllegalArgumentException("number must be positive");
            }
        }
    }

    /**
     * Immutable observation used for classification and evidence.
     *
     * @param phase current physical-attempt phase
     * @param attemptsStarted number of physical attempts started so far
     */
    public record Snapshot(Phase phase, int attemptsStarted) {
        /**
         * Validates the reported phase and non-negative number of started attempts.
         *
         * @param phase current physical-attempt phase
         * @param attemptsStarted number of physical attempts started so far
         */
        public Snapshot {
            phase = Objects.requireNonNull(phase, "phase");
            if (attemptsStarted < 0) {
                throw new IllegalArgumentException("attemptsStarted must not be negative");
            }
        }

        /**
         * {@return true only when no physical Provider attempt can still be active and no earlier outcome is unknown}
         */
        public boolean provesNoActiveAttempt() {
            return phase == Phase.NOT_DISPATCHED || phase == Phase.BETWEEN_ATTEMPTS || phase == Phase.SETTLED_KNOWN;
        }
    }

    private final AtomicReference<Snapshot> state = new AtomicReference<>(new Snapshot(Phase.UNREPORTED, 0));

    /**
     * Creates an unreported logical call with zero recorded physical attempts.
     * This initial state neither proves non-dispatch nor reports an active Provider attempt.
     */
    public ModelCallOccurrence() {
    }

    /**
     * Reports that the logical call has not crossed a physical dispatch boundary.
     */
    public void reportNotDispatched() {
        while (true) {
            Snapshot current = state.get();
            if (current.phase() != Phase.UNREPORTED) {
                return;
            }
            if (state.compareAndSet(current, new Snapshot(Phase.NOT_DISPATCHED, current.attemptsStarted()))) {
                return;
            }
        }
    }

    /**
     * Starts the next exact physical attempt.
     *
     * @return identity required to settle this attempt
     */
    public Attempt beginAttempt() {
        while (true) {
            Snapshot current = state.get();
            if (current.phase() != Phase.NOT_DISPATCHED && current.phase() != Phase.BETWEEN_ATTEMPTS
                    && current.phase() != Phase.UNREPORTED) {
                throw new IllegalStateException("Cannot begin a Provider attempt from " + current.phase());
            }
            Snapshot next = new Snapshot(Phase.IN_FLIGHT, current.attemptsStarted() + 1);
            if (state.compareAndSet(current, next)) {
                return new Attempt(next.attemptsStarted());
            }
        }
    }

    /**
     * Settles an attempt with a known outcome and records whether retry remains pending.
     *
     * @param attempt exact identity returned when this attempt began
     * @param retryPending whether another attempt remains planned but has not dispatched
     */
    public void settleKnown(Attempt attempt, boolean retryPending) {
        settle(attempt, retryPending ? Phase.BETWEEN_ATTEMPTS : Phase.SETTLED_KNOWN);
    }

    /**
     * Settles an attempt whose Provider outcome cannot be proven.
     *
     * @param attempt exact identity returned when this attempt began
     */
    public void settleUnknown(Attempt attempt) {
        settle(attempt, Phase.SETTLED_UNKNOWN);
    }

    /**
     * Records that a planned retry was abandoned before its next dispatch.
     */
    public void finishBetweenAttempts() {
        while (true) {
            Snapshot current = state.get();
            if (current.phase() != Phase.BETWEEN_ATTEMPTS) {
                return;
            }
            if (state.compareAndSet(current, new Snapshot(Phase.SETTLED_KNOWN, current.attemptsStarted()))) {
                return;
            }
        }
    }

    /**
     * {@return current immutable occurrence facts}
     */
    public Snapshot snapshot() {
        return state.get();
    }

    private void settle(Attempt attempt, Phase phase) {
        Objects.requireNonNull(attempt, "attempt");
        while (true) {
            Snapshot current = state.get();
            if (current.phase() != Phase.IN_FLIGHT || current.attemptsStarted() != attempt.number()) {
                return;
            }
            if (state.compareAndSet(current, new Snapshot(phase, current.attemptsStarted()))) {
                return;
            }
        }
    }
}
