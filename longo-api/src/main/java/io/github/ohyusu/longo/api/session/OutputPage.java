package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * A bounded page of the original output collection at a fixed read cut. Structural validation grants no authority or execution guarantee.
 */
public final class OutputPage {
    private final String collectionRef;
    private final ReadCut readCut;
    private final List<OutputRef> items;
    private final Optional<String> nextPageRef;

    private OutputPage(String collectionRef, ReadCut readCut, List<OutputRef> items, Optional<String> nextPageRef) {
        this.collectionRef = WireScalars.opaqueRef(collectionRef, "collectionRef");
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.items = ObservationValues.list(items, 0, 100);
        this.nextPageRef = ObservationValues.ref(nextPageRef);
        ObservationValues.unique(this.items.stream().map(OutputRef::outputId).toList());
    }

    /**
     * Creates a bounded page of output references with unique output identities.
     *
     * @param collectionRef opaque identity of the fixed collection
     * @param readCut authority prefix declared for this page
     * @param items zero to 100 output references, copied into an immutable list
     * @param nextPageRef opaque continuation reference, absent at the end of this collection
     * @return immutable page declaration
     */
    public static OutputPage of(String collectionRef, ReadCut readCut, List<OutputRef> items,
            Optional<String> nextPageRef) {
        return new OutputPage(collectionRef, readCut, items, nextPageRef);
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
     * Returns the immutable page of output references with unique output identities.
     *
     * @return the immutable page of output references with unique output identities
     */
    public List<OutputRef> items() {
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
                || other instanceof OutputPage that && collectionRef.equals(that.collectionRef)
                && readCut.equals(that.readCut) && items.equals(that.items) && nextPageRef.equals(that.nextPageRef);
    }

    @Override
    public int hashCode() {
        return Objects.hash(collectionRef, readCut, items, nextPageRef);
    }

    @Override
    public String toString() {
        return "OutputPage[redacted]";
    }
}
