package io.github.ohyusu.longo.durable.admission;

import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Objects;

/**
 * Current disposition with the accepted Request unchanged across every retry.
 *
 * @param scope authority scope containing the queued input
 * @param request immutable intent and replay material retained at acceptance
 * @param sequence acceptance order used to select pending input
 * @param acceptedAt original database acceptance instant
 * @param state current queue disposition, separate from the bound Run's business outcome
 * @param runId bound Process Run, or null before binding
 * @param appliedSessionHead Session head selected for application, or null before binding
 * @param appliedHistoryHead committed history horizon selected for application, or null before binding
 * @param decidedAt recorded disposition decision time, or null while pending
 * @param reason retained disposition reason, when one was recorded
 */
public record DurableAgentSubmission(String scope, Request request, long sequence, Instant acceptedAt, State state,
        ProcessRunId runId, Long appliedSessionHead, Long appliedHistoryHead, Instant decidedAt, String reason) {
    /**
     * Queue dispositions; none substitutes for the bound Run's execution or business outcome.
     */
    public enum State {
        /** Accepted input awaits a Run binding. */
        PENDING,
        /** A Run binding is retained, independently of whether execution has completed. */
        APPLIED,
        /** Input was withdrawn or its Session Turn terminalized; retained Run and reason provide context. */
        WITHDRAWN,
        /** Invalid retained input was permanently refused before promotion. */
        REJECTED,
        /** A frozen acceptance or execution deadline elapsed while the input was pending. */
        EXPIRED
    }

    /**
     * definitionId is an immutable application definition identity, never a mutable alias.
     * payload retains the application's versioned replay material. A null fixedHistoryHead means
     * latest committed history at application; otherwise that exact earlier horizon is retained.
     * Both deadlines are absolute and frozen at acceptance. The application must pass the retained
     * executionDeadline into its Agent preparation; it is not inferred or extended by CF.
     */
    public record Request(String requestId, byte[] canonicalIntent, String sessionId, Long fixedHistoryHead,
            String definitionId, byte[] payload, Instant expiresAt, Instant executionDeadline) {
        /**
         * Copies bounded replay bytes and freezes both deadlines at microsecond precision.
         *
         * @param requestId scope-local identity reused for exactly the same accepted input
         * @param canonicalIntent complete intent bytes used to reject conflicting identity reuse
         * @param sessionId Session whose ordered input queue owns this request
         * @param fixedHistoryHead exact committed history horizon, or null to select the head at application
         * @param definitionId immutable application definition identity
         * @param payload versioned application material needed to prepare this input after restart
         * @param expiresAt absolute queue-expiry deadline, or null when absent
         * @param executionDeadline absolute deadline passed into execution preparation, or null when absent
         * @throws IllegalArgumentException if text, byte lengths or the history horizon exceed their bounds
         * @throws NullPointerException if either byte array is null
         */
        public Request {
            requestId = text(requestId, "requestId", 160);
            canonicalIntent = bytes(canonicalIntent, "canonicalIntent");
            sessionId = text(sessionId, "sessionId", 160);
            definitionId = text(definitionId, "definitionId", 512);
            payload = bytes(payload, "payload");
            if (fixedHistoryHead != null && fixedHistoryHead < 0) {
                throw new IllegalArgumentException("fixedHistoryHead must be nonnegative");
            }
            expiresAt = expiresAt == null ? null : expiresAt.truncatedTo(ChronoUnit.MICROS);
            executionDeadline = executionDeadline == null ? null : executionDeadline.truncatedTo(ChronoUnit.MICROS);
        }

        /**
         * @return a defensive copy of the complete accepted intent bytes
         */
        @Override
        public byte[] canonicalIntent() {
            return canonicalIntent.clone();
        }

        /**
         * @return a defensive copy of the versioned application replay material
         */
        @Override
        public byte[] payload() {
            return payload.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Request value && requestId.equals(value.requestId)
                    && Arrays.equals(canonicalIntent, value.canonicalIntent) && sessionId.equals(value.sessionId)
                    && Objects.equals(fixedHistoryHead, value.fixedHistoryHead)
                    && definitionId.equals(value.definitionId) && Arrays.equals(payload, value.payload)
                    && Objects.equals(expiresAt, value.expiresAt) && Objects.equals(executionDeadline, value.executionDeadline);
        }

        @Override
        public int hashCode() {
            return Objects.hash(requestId, Arrays.hashCode(canonicalIntent), sessionId, fixedHistoryHead, definitionId,
                    Arrays.hashCode(payload), expiresAt, executionDeadline);
        }
    }

    private static String text(String value, String name, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum) {
            throw new IllegalArgumentException(name + " must be bounded text");
        }
        return value;
    }

    private static byte[] bytes(byte[] value, String name) {
        Objects.requireNonNull(value, name);
        if (value.length < 1 || value.length > 1048576) {
            throw new IllegalArgumentException(name + " must contain 1..1048576 bytes");
        }
        return value.clone();
    }
}
