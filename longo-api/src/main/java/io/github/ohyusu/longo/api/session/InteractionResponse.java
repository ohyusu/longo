package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * An interaction observation paired with the authority read cut. Structural validation grants no authority or execution guarantee.
 */
public final class InteractionResponse {
    private final ReadCut readCut;
    private final InteractionView interaction;

    private InteractionResponse(ReadCut readCut, InteractionView interaction) {
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.interaction = Objects.requireNonNull(interaction, "interaction");
        ObservationValues.interaction(interaction, readCut);
    }

    /**
     * Binds an Interaction observation to a matching scope and a containing authority prefix.
     *
     * @param readCut authority read cut containing the Interaction revision
     * @param interaction Interaction view whose identity and revision are checked against the cut
     * @return immutable Interaction response
     */
    public static InteractionResponse of(ReadCut readCut, InteractionView interaction) {
        return new InteractionResponse(readCut, interaction);
    }

    /**
     * Returns the authority prefix declared for this observation.
     *
     * @return the authority prefix declared for this observation
     */
    public ReadCut readCut() {
        return readCut;
    }

    /**
     * Returns the Interaction observation contained within the declared read cut.
     *
     * @return the Interaction observation contained within the declared read cut
     */
    public InteractionView interaction() {
        return interaction;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof InteractionResponse that && readCut.equals(that.readCut)
                && interaction.equals(that.interaction);
    }

    @Override
    public int hashCode() {
        return Objects.hash(readCut, interaction);
    }

    @Override
    public String toString() {
        return "InteractionResponse[redacted]";
    }
}
