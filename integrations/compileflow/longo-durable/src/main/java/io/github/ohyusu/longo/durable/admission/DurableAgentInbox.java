package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.DurableAgentEventDestination;
import java.util.Objects;
import java.util.UUID;

/**
 * Persistent interaction destination; deadline delivery never schedules Agent execution itself.
 */
public interface DurableAgentInbox extends DurableAgentEventDestination {
    /**
     * Deliver a bounded batch of expired interactions. Must be safe across concurrent Hosts.
     * A failed item must not prevent later items from being visited. Report unresolved scan failures
     * until a complete clean scan establishes that delivery has recovered.
     *
     * @param agents service for the same authority, used to settle expired approval Waits
     */
    void expireDue(DurableAgentService agents);

    /**
     * A bounded diagnostic safe for Host health reporting. Never retains the failed event,
     * exception message, cause, or plaintext capability.
     */
    final class ExpiryFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /**
         * The expiry operation that failed, without retaining event content or capabilities.
         */
        public enum Stage {
            /** Discover the bounded set of expired interactions. */
            SCAN,
            /** Read and validate one persisted interaction event. */
            READ,
            /** Retire the public prompt or settle its expired approval Wait. */
            RETIRE
        }

        /**
         * Creates a diagnostic containing only the event identity, stage and bounded exception class name.
         *
         * @param eventId affected event, or null when discovery failed before an event was selected
         * @param stage expiry operation that failed
         * @param failureType exception class to report without its message, cause or stack trace
         * @throws NullPointerException if the stage or failure type is null
         */
        public ExpiryFailure(UUID eventId, Stage stage, Class<? extends RuntimeException> failureType) {
            super(diagnostic(eventId, stage, failureType), null, false, false);
        }

        private static String diagnostic(UUID eventId, Stage stage, Class<? extends RuntimeException> failureType) {
            String type = Objects.requireNonNull(failureType, "failureType").getName();
            if (type.length() > 160) {
                type = type.substring(0, 160);
            }
            return "Inbox expiry " + Objects.requireNonNull(stage, "stage") + " failed"
                    + (eventId == null ? "" : " for event " + eventId) + " (" + type + ')';
        }
    }
}
