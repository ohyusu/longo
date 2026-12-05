package io.github.ohyusu.longo.durable.session;

import java.util.List;
import java.util.Optional;

/**
 * One immutable authorized output snapshot page.
 * @hidden
 */
public record OutputPage(ReadCut readCut, String collectionRef, long totalCount, List<Item> items,
        Optional<String> nextPageRef) {
    /**
     * Copies the selected output descriptors for the already authorized snapshot.
     *
     * @param readCut authority revision and permission view of the snapshot
     * @param collectionRef fixed output collection identity
     * @param totalCount number of outputs in that collection, independent of this page's size
     * @param items output descriptors selected for this page
     * @param nextPageRef continuation within the same collection, or empty at its end
     */
    public OutputPage {
        items = List.copyOf(items);
    }

    /**
     * Descriptor of retained output material; it contains no output body or new disclosure grant.
     *
     * @param outputId identity of the output within the selected collection
     * @param kind closed output classification from the projection
     * @param contentRef exact retained content reference
     * @param byteLength encoded length of the referenced material
     * @param mediaType declared media type of that material
     */
    public record Item(String outputId, String kind, String contentRef, long byteLength, String mediaType) {}
}
