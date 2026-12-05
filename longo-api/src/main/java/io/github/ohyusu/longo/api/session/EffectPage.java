package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * A bounded page of the original effect collection at a fixed read cut. Structural validation grants no authority or execution guarantee.
 */
public final class EffectPage {
    private final String collectionRef;
    private final ReadCut readCut;
    private final List<EffectObservation> items;
    private final Optional<String> nextPageRef;

    private EffectPage(String collectionRef, ReadCut readCut, List<EffectObservation> items,
            Optional<String> nextPageRef) {
        this.collectionRef = WireScalars.opaqueRef(collectionRef, "collectionRef");
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.items = ObservationValues.list(items, 0, 100);
        this.nextPageRef = ObservationValues.ref(nextPageRef);
        ObservationValues.unique(this.items.stream().map(EffectObservation::operationRef).toList());
        for (EffectObservation item : this.items) {
            if (item.operationRef().scope().equals(this.readCut.scope())) {
                ObservationValues.revision(item.revision(), this.readCut);
            }
        }
    }

    /**
     * Creates a bounded page of effect observations with unique operation identities.
     * Revisions in the page authority's scope must be covered by its prefix;
     * revisions of operations in other authority scopes are independent.
     *
     * @param collectionRef opaque identity of the fixed collection
     * @param readCut authority prefix declared for this page
     * @param items zero to 100 effect observations, copied into an immutable list
     * @param nextPageRef opaque continuation reference, absent at the end of this collection
     * @return immutable page declaration
     */
    public static EffectPage of(String collectionRef, ReadCut readCut, List<EffectObservation> items,
            Optional<String> nextPageRef) {
        return new EffectPage(collectionRef, readCut, items, nextPageRef);
    }

    /**
     * Returns the opaque identity of the fixed collection.
     *
     * @return the opaque identity of the fixed collection
     */
    public String collectionRef() {
        return collectionRef;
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
     * Returns the immutable page of effect observations with unique operation identities.
     *
     * @return the immutable page of effect observations with unique operation identities
     */
    public List<EffectObservation> items() {
        return items;
    }

    /**
     * Returns the optional opaque continuation reference for that collection.
     *
     * @return the optional opaque continuation reference for that collection
     */
    public Optional<String> nextPageRef() {
        return nextPageRef;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof EffectPage that && collectionRef.equals(that.collectionRef)
                && readCut.equals(that.readCut) && items.equals(that.items) && nextPageRef.equals(that.nextPageRef);
    }

    @Override
    public int hashCode() {
        return Objects.hash(collectionRef, readCut, items, nextPageRef);
    }

    @Override
    public String toString() {
        return "EffectPage[redacted]";
    }
}
