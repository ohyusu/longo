package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Exact source identity. Content equality does not make two references the same source. */
public sealed interface MemorySourceRef permits MemorySourceRef.SubmissionSource, MemorySourceRef.OutputSource {
    /**
     * Binds a source to one original Session submission command in the same authority scope.
     *
     * @param session Session that owns the original submission
     * @param submission original submission command identity
     */
    record SubmissionSource(SessionRef session, CommandRef submission) implements MemorySourceRef {
        /**
         * Checks that both source identities are present and share their authority scope.
         *
         * @param session non-null original Session
         * @param submission non-null original submission command
         * @throws NullPointerException if either identity is null
         * @throws IllegalArgumentException if the authority scopes differ
         */
        public SubmissionSource { Objects.requireNonNull(session); Objects.requireNonNull(submission); if(!session.scope().equals(submission.scope()))throw new IllegalArgumentException("Submission source scope mismatch"); }
        @Override public String toString(){return "SubmissionSource[redacted]";}
    }
    /**
     * Binds a retained output reference to its original Turn; equal bytes do not merge source identities.
     *
     * @param turn original Turn owning the output
     * @param output exact output reference selected from that Turn
     */
    record OutputSource(TurnRef turn, OutputRef output) implements MemorySourceRef {
        /**
         * Requires both original coordinates; the source authority verifies their ownership when used.
         *
         * @param turn non-null original Turn identity
         * @param output non-null original output reference
         * @throws NullPointerException if either value is null
         */
        public OutputSource { Objects.requireNonNull(turn);Objects.requireNonNull(output); }
        @Override public String toString(){return "OutputSource[redacted]";}
    }
}
