package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Exact creation intent. Absent fields remain absent; no client-side profile defaults are inserted.
 */
public final class CreateSessionRequest {
    private final Optional<String> releaseRef;
    private final Optional<List<GuaranteeRef>> requiredGuarantees;
    private final Optional<Limits> requestedLimits;

    private CreateSessionRequest(Optional<String> releaseRef, Optional<List<GuaranteeRef>> guarantees,
            Optional<Limits> limits) {
        this.releaseRef = Objects
            .requireNonNull(releaseRef, "releaseRef")
            .map(s -> WireScalars.digest(s, "releaseRef"));
        this.requiredGuarantees = Objects.requireNonNull(guarantees, "guarantees").map(List::copyOf);
        this.requestedLimits = Objects.requireNonNull(limits, "limits");
    }

    /**
     * Leaves every optional creation field absent so authority defaults remain an admission-time decision.
     *
     * @return creation intent with no client-selected defaults
     */
    public static CreateSessionRequest defaults() {
        return of(Optional.empty(), Optional.empty(), Optional.empty());
    }

    /**
     * Creates exact Session intent while preserving absent fields and copying any guarantee list.
     *
     * @param release optional digest of the requested Release
     * @param guarantees optional required guarantees; an absent list remains absent
     * @param limits optional requested limits, without substituting authority defaults
     * @return immutable creation request
     */
    public static CreateSessionRequest of(Optional<String> release, Optional<List<GuaranteeRef>> guarantees,
            Optional<Limits> limits) {
        return new CreateSessionRequest(release, guarantees, limits);
    }

    /**
     * Returns the optional requested Release digest.
     *
     * @return the optional requested Release digest
     */
    public Optional<String> releaseRef() {
        return releaseRef;
    }

    /**
     * Returns the optional immutable list of required guarantees.
     *
     * @return the optional immutable list of required guarantees
     */
    public Optional<List<GuaranteeRef>> requiredGuarantees() {
        return requiredGuarantees;
    }

    /**
     * Returns the optional explicitly requested Session limits.
     *
     * @return the optional explicitly requested Session limits
     */
    public Optional<Limits> requestedLimits() {
        return requestedLimits;
    }

    @Override
    public String toString() {
        return "CreateSessionRequest[redacted]";
    }

    /**
     * Optional positive bounds requested at Session creation; absent bounds remain unspecified.
     */
    public static final class Limits {
        private final OptionalLong turns, queued, bytes;

        private Limits(OptionalLong turns, OptionalLong queued, OptionalLong bytes) {
            this.turns = checked(turns);
            this.queued = checked(queued);
            this.bytes = checked(bytes);
        }

        private static OptionalLong checked(OptionalLong value) {
            Objects
                .requireNonNull(value, "limit")
                .ifPresent(n -> WireScalars.positiveCount(n, "limit"));
            return value;
        }

        /**
         * Creates requested Session bounds without selecting defaults for absent values.
         *
         * @param maxAcceptedTurns optional positive limit on accepted Turns
         * @param maxQueuedTurns optional positive limit on queued Turns
         * @param maxInputBytesPerCommand optional positive input-byte limit for each command
         * @return immutable requested limits
         */
        public static Limits of(OptionalLong maxAcceptedTurns, OptionalLong maxQueuedTurns,
                OptionalLong maxInputBytesPerCommand) {
            return new Limits(maxAcceptedTurns, maxQueuedTurns, maxInputBytesPerCommand);
        }

        /**
         * Returns the optional maximum number of accepted Turns.
         *
         * @return the optional maximum number of accepted Turns
         */
        public OptionalLong maxAcceptedTurns() {
            return turns;
        }

        /**
         * Returns the optional maximum number of queued Turns.
         *
         * @return the optional maximum number of queued Turns
         */
        public OptionalLong maxQueuedTurns() {
            return queued;
        }

        /**
         * Returns the optional input-byte limit per command.
         *
         * @return the optional input-byte limit per command
         */
        public OptionalLong maxInputBytesPerCommand() {
            return bytes;
        }
    }
}
