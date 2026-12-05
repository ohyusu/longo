package io.github.ohyusu.longo.durable.session;

import java.util.List;
import java.util.Optional;

/**
 * Explicitly partial evidence projection; an empty known set is not proof that no effects occurred.
 * @hidden
 */
public record EffectPage(ReadCut readCut, String collectionRef, String coverage, long knownApplied, long knownNotApplied,
        long unknown, long pending, List<Object> items, Optional<String> nextPageRef) {
    /**
     * Copies the selected item list while retaining the original read cut and coverage counters.
     *
     * @param readCut authority revision and permission view used to select these items
     * @param collectionRef identity of the fixed effect collection
     * @param coverage declared completeness of the effect projection
     * @param knownApplied number of effects with retained evidence of application
     * @param knownNotApplied number of effects with retained evidence of non-application
     * @param unknown number of effects whose application outcome is uncertain
     * @param pending number of effects still awaiting an observed application outcome
     * @param items selected effect projections for this page
     * @param nextPageRef continuation within the same collection, or empty at its end
     */
    public EffectPage {
        items = List.copyOf(items);
    }
}
