package io.github.ohyusu.longo.core.interpreter;

import java.time.Instant;
import java.util.function.BooleanSupplier;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;

/**
 * Reference-interpreter mechanism for control claim linearization.
 *
 * <p>This is deliberately not an Agent API. A Harness may bind a durable,
 * mutable inbox at this seam; the minimal Kernel only relies on offer, claim,
 * post-Session-commit consumption and terminal settlement boundaries.</p>
 */
public interface RunControlInbox {
    /** Logical ordinary admission, not proof of physical handler exit. @hidden */
    interface OrdinaryPermit extends AutoCloseable {
        @Override void close();
        /** No-op permit for a standalone Run without a Session ordinary-work gate. */
        OrdinaryPermit UNRESTRICTED = () -> {};
    }

    /**
     * Acquires one ordinary boundary against the original owner gate. Waiting may
     * return without permission only on cancellation/deadline; the interpreter
     * checks both immediately before invoking external work. Default standalone
     * runs have no Session pause authority.
     *
     * @param deadline absolute Run deadline limiting any wait for the owner gate
     * @param cancelled current cancellation signal, rechecked before external work
     * @return permit to release after the boundary; the caller still checks cancellation and deadline
     * @throws InterruptedException if waiting for the original owner gate is interrupted
     */
    default OrdinaryPermit acquireOrdinary(Instant deadline, BooleanSupplier cancelled)
            throws InterruptedException { return OrdinaryPermit.UNRESTRICTED; }

    /** Wakes an original ordinary condition after cancellation, without clearing causes. */
    default void wakeOrdinary() {}

    /**
     * Current mechanism placement; it is not a universal scheduling law.
     */
    enum Placement {
        /**
         * Input claimed before the next Provider request.
         */
        STEERING,
        /**
         * Input claimed after a candidate final response.
         */
        FOLLOW_UP
    }

    /**
     * Makes one exact USER input visible to later claims.
     *
     * @param placement control placement
     * @param message accepted USER input
     */
    void offer(Placement placement, AgentMessage message);

    /**
     * Atomically claims every currently pending input at this placement.
     *
     * @param placement control placement
     * @return claimed inputs in FIFO order
     */
    List<AgentMessage> claim(Placement placement);

    /**
     * Records that exact claimed inputs crossed the Session commit boundary.
     *
     * @param messages claimed inputs committed to the Session
     */
    void markConsumed(List<AgentMessage> messages);

    /**
     * Settles inputs still owned by a terminal run.
     *
     * @param termination run termination classification
     */
    void settleRun(RunTermination termination);

    /**
     * Process-local default used when no Harness inbox is bound. Both placements
     * share a limit of 1024 pending inputs and 16 MiB of accounted input units.
     * Capacity is checked before acceptance and released by claim or settlement.
     * This backlog policy is independent of the final Provider request budgets.
     *
     * @return an independent process-local FIFO inbox
     */
    static RunControlInbox inMemory() {
        return new InMemory();
    }

    /**
     * Minimal process-local mechanism retaining existing FIFO behavior.
     */
    final class InMemory implements RunControlInbox {
        private static final int MAX_PENDING_MESSAGES = 1_024;
        private static final long MAX_PENDING_UNITS = 16L * 1_024 * 1_024;
        private final Queue<AgentMessage> steering = new ArrayDeque<>();
        private final Queue<AgentMessage> followUps = new ArrayDeque<>();
        private long steeringUnits;
        private long followUpUnits;

        /** Creates independent empty FIFO queues for process-local controls. */
        public InMemory() {
        }

        @Override
        public synchronized void offer(Placement placement, AgentMessage message) {
            Queue<AgentMessage> destination = queue(placement);
            AgentMessage exact = Objects.requireNonNull(message, "message");
            if (steering.size() + followUps.size() >= MAX_PENDING_MESSAGES) {
                throw new IllegalStateException("Run control inbox pending input capacity was exhausted");
            }
            long units = AgentModelBudget.messageCharacters(exact);
            if (units > MAX_PENDING_UNITS - steeringUnits - followUpUnits) {
                throw new IllegalStateException("Run control inbox pending input size was exhausted");
            }
            destination.add(exact);
            if (placement == Placement.STEERING) steeringUnits += units;
            else followUpUnits += units;
        }

        @Override
        public synchronized List<AgentMessage> claim(Placement placement) {
            Queue<AgentMessage> queue = queue(placement);
            List<AgentMessage> claimed = new ArrayList<>(queue.size());
            AgentMessage message;
            while ((message = queue.poll()) != null) {
                claimed.add(message);
            }
            if (placement == Placement.STEERING) steeringUnits = 0;
            else followUpUnits = 0;
            return List.copyOf(claimed);
        }

        @Override
        public void markConsumed(List<AgentMessage> messages) {
            Objects.requireNonNull(messages, "messages");
        }

        @Override
        public synchronized void settleRun(RunTermination termination) {
            Objects.requireNonNull(termination, "termination");
            steering.clear();
            followUps.clear();
            steeringUnits = 0;
            followUpUnits = 0;
        }

        private Queue<AgentMessage> queue(Placement placement) {
            return Objects.requireNonNull(placement, "placement") == Placement.STEERING ? steering : followUps;
        }
    }
}
