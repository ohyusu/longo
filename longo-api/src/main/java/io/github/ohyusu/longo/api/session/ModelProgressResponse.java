package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Optional;

/**
 * Current, loss-tolerant display progress for an authorized Turn.
 * This response has no durable read cut or recovery cursor. An absent preview can mean
 * no model observation, capacity eviction, another worker, a restarted observation owner,
 * or a current restriction on disclosure of source-derived content.
 *
 * @param turnRef original authorized Turn
 * @param preview optional current process-local text prefix; never an adopted output
 */
public record ModelProgressResponse(TurnRef turnRef, Optional<Preview> preview) {
    /**
     * Validates the authorized Turn identity and optional current preview.
     *
     * @param turnRef original authorized Turn
     * @param preview optional process-local display prefix, never an adopted output
     */
    public ModelProgressResponse {
        Objects.requireNonNull(turnRef, "turnRef");
        Objects.requireNonNull(preview, "preview");
    }

    /**
     * @param turnRef authorized original Turn
     * @return observation with no retained preview
     */
    public static ModelProgressResponse unavailable(TurnRef turnRef) {
        return new ModelProgressResponse(turnRef, Optional.empty());
    }

    /**
     * A cumulative prefix for one model observation lifetime. Replace the previous display
     * when its identity changes; never concatenate snapshots or use them to reconstruct a result.
     * Closing observation does not mean the model, Turn, or business effect completed.
     *
     * @param observationId process-local display identity, not an execution key
     * @param throughSequence last original model observation included, not a durable cursor
     * @param text bounded cumulative output-text prefix, excluding tool arguments and provider attributes
     * @param truncated whether any output text may be missing
     * @param observationClosed whether this observation scope ended, without any outcome implication
     */
    public record Preview(String observationId, long throughSequence, String text,
            boolean truncated, boolean observationClosed) {
        /** Maximum retained UTF-16 characters for one current text prefix. */
        public static final int MAX_CHARACTERS = 65_536;

        /**
         * Validates one bounded cumulative observation snapshot.
         *
         * @param observationId process-local display identity
         * @param throughSequence nonnegative last included observation sequence
         * @param text cumulative text prefix within {@link #MAX_CHARACTERS}
         * @param truncated whether output text may be missing
         * @param observationClosed whether this observation scope ended
         */
        public Preview {
            observationId = WireScalars.opaqueRef(observationId, "observationId");
            if (throughSequence < 0) throw new IllegalArgumentException("throughSequence must not be negative");
            Objects.requireNonNull(text, "text");
            if (text.length() > MAX_CHARACTERS) throw new IllegalArgumentException("Model preview exceeds its bound");
        }

        @Override public String toString() {
            return "ModelProgressPreview[observationId=" + observationId + ", throughSequence=" + throughSequence
                    + ", characters=" + text.length() + ", truncated=" + truncated
                    + ", observationClosed=" + observationClosed + ']';
        }
    }
}
