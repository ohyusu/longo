package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * A Turn observation associated with one authority prefix and disclosure view.
 *
 * <p>The Turn's revision must be covered by the cut and its Session must share the
 * same scope. This structural association does not authenticate the authority or
 * prove completion, verification, delivery or business effects.</p>
 */
public final class TurnResponse {
    private final ReadCut readCut;
    private final TurnView turn;

    private TurnResponse(ReadCut readCut, TurnView turn) {
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.turn = Objects.requireNonNull(turn, "turn");
        ObservationValues.turn(turn, readCut);
    }

    /**
     * Creates an immutable response after checking the Turn's scope and covered revision.
     *
     * @param readCut authority prefix and disclosure view covering the response
     * @param turn Turn observation within that scope and revision
     * @return validated Turn response
     */
    public static TurnResponse of(ReadCut readCut, TurnView turn) {
        return new TurnResponse(readCut, turn);
    }

    /**
     * Returns the authority cut covering this Turn observation.
     *
     * @return response read cut
     */
    public ReadCut readCut() {
        return readCut;
    }

    /**
     * Returns the immutable Turn facts observed within the response cut.
     *
     * @return associated Turn view
     */
    public TurnView turn() {
        return turn;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof TurnResponse that && readCut.equals(that.readCut)
                && turn.equals(that.turn);
    }

    @Override
    public int hashCode() {
        return Objects.hash(readCut, turn);
    }

    @Override
    public String toString() {
        return "TurnResponse[redacted]";
    }
}
