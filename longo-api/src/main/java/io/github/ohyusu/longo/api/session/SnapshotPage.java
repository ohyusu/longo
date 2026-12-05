package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * A bounded immutable page belonging to one fixed Session snapshot collection.
 *
 * <p>Pages retain the authority-supplied order and the complete read cut. They do
 * not refresh an original receipt or grant permission for a later disclosure.</p>
 */
public sealed interface SnapshotPage permits SnapshotPage.Commands, SnapshotPage.Turns, SnapshotPage.Interactions {
    /**
     * Returns the retained snapshot identity to which this page belongs.
     *
     * @return opaque snapshot reference
     */
    String snapshotRef();

    /**
     * Returns the fixed authority prefix and disclosure view shared by the page.
     *
     * @return complete snapshot read cut
     */
    ReadCut readCut();

    /**
     * Returns the authority-supplied continuation within this fixed collection.
     *
     * @return next-page reference, or empty at the end
     */
    Optional<String> nextPageRef();

    /**
     * Identifies which of the snapshot's three collections this page represents.
     *
     * @return one of {@code commands}, {@code turns} or {@code interactions}
     */
    String collection();

    /**
     * A fixed snapshot page of command observations.
     *
     * <p>The copied list preserves input order; original command references are unique and observations fit the supplied cut.</p>
     */
    final class Commands implements SnapshotPage {
        private final String snapshotRef;
        private final ReadCut readCut;
        private final List<CommandView> items;
        private final Optional<String> nextPageRef;

        private Commands(String snapshotRef, ReadCut readCut, List<CommandView> items, Optional<String> nextPageRef) {
            this.snapshotRef = WireScalars.opaqueRef(snapshotRef, "snapshotRef");
            this.readCut = Objects.requireNonNull(readCut, "readCut");
            this.items = ObservationValues.list(items, 0, 100);
            this.nextPageRef = ObservationValues.ref(nextPageRef);
            this.items.forEach(v -> ObservationValues.command(v, readCut));
            ObservationValues.unique(this.items
                .stream()
                .map(v -> v.receipt().commandRef())
                .toList());
            ObservationValues.sameSessions(this.items
                .stream()
                .map(v -> CommandReceipt.targetSession(v.receipt().result()))
                .toList());
        }

        /**
         * Creates a bounded command page with structural identity and cut checks.
         *
         * @param snapshotRef opaque identity of the original snapshot
         * @param readCut fixed authority prefix and disclosure view
         * @param items zero to 100 non-null observations in snapshot order
         * @param nextPageRef opaque continuation in the same collection, or empty at the end
         * @return immutable command page
         */
        public static Commands of(String snapshotRef, ReadCut readCut, List<CommandView> items,
                Optional<String> nextPageRef) {
            return new Commands(snapshotRef, readCut, items, nextPageRef);
        }

        /**
         * Returns the original snapshot identity for this page.
         *
         * @return opaque snapshot reference
         */
        public String snapshotRef() {
            return snapshotRef;
        }

        /**
         * Returns the complete snapshot read cut retained by this page.
         *
         * @return fixed authority prefix and disclosure view
         */
        public ReadCut readCut() {
            return readCut;
        }

        /**
         * Returns the immutable command observations in their supplied order.
         *
         * @return bounded immutable item list
         */
        public List<CommandView> items() {
            return items;
        }

        /**
         * Returns the continuation within the same fixed snapshot collection.
         *
         * @return next-page reference, or empty at the end
         */
        public Optional<String> nextPageRef() {
            return nextPageRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Commands that && snapshotRef.equals(that.snapshotRef)
                    && readCut.equals(that.readCut) && items.equals(that.items) && nextPageRef.equals(that.nextPageRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(snapshotRef, readCut, items, nextPageRef);
        }

        @Override
        public String toString() {
            return "Commands[redacted]";
        }

        /**
         * Identifies this page's command collection.
         *
         * @return the literal {@code commands}
         */
        public String collection() {
            return "commands";
        }
    }

    /**
     * A fixed snapshot page of Turn observations.
     *
     * <p>The copied list preserves input order; Turn references are unique and all entries belong to one Session at the supplied cut.</p>
     */
    final class Turns implements SnapshotPage {
        private final String snapshotRef;
        private final ReadCut readCut;
        private final List<TurnView> items;
        private final Optional<String> nextPageRef;

        private Turns(String snapshotRef, ReadCut readCut, List<TurnView> items, Optional<String> nextPageRef) {
            this.snapshotRef = WireScalars.opaqueRef(snapshotRef, "snapshotRef");
            this.readCut = Objects.requireNonNull(readCut, "readCut");
            this.items = ObservationValues.list(items, 0, 100);
            this.nextPageRef = ObservationValues.ref(nextPageRef);
            this.items.forEach(v -> ObservationValues.turn(v, readCut));
            ObservationValues.unique(this.items.stream().map(TurnView::turnRef).toList());
            ObservationValues.sameSessions(this.items
                .stream()
                .map(v -> v.turnRef().sessionRef())
                .toList());
        }

        /**
         * Creates a bounded Turn page with structural identity and cut checks.
         *
         * @param snapshotRef opaque identity of the original snapshot
         * @param readCut fixed authority prefix and disclosure view
         * @param items zero to 100 non-null observations in snapshot order
         * @param nextPageRef opaque continuation in the same collection, or empty at the end
         * @return immutable Turn page
         */
        public static Turns of(String snapshotRef, ReadCut readCut, List<TurnView> items, Optional<String> nextPageRef) {
            return new Turns(snapshotRef, readCut, items, nextPageRef);
        }

        /**
         * Returns the original snapshot identity for this page.
         *
         * @return opaque snapshot reference
         */
        public String snapshotRef() {
            return snapshotRef;
        }

        /**
         * Returns the complete snapshot read cut retained by this page.
         *
         * @return fixed authority prefix and disclosure view
         */
        public ReadCut readCut() {
            return readCut;
        }

        /**
         * Returns the immutable Turn observations in their supplied order.
         *
         * @return bounded immutable item list
         */
        public List<TurnView> items() {
            return items;
        }

        /**
         * Returns the continuation within the same fixed snapshot collection.
         *
         * @return next-page reference, or empty at the end
         */
        public Optional<String> nextPageRef() {
            return nextPageRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Turns that && snapshotRef.equals(that.snapshotRef)
                    && readCut.equals(that.readCut) && items.equals(that.items) && nextPageRef.equals(that.nextPageRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(snapshotRef, readCut, items, nextPageRef);
        }

        @Override
        public String toString() {
            return "Turns[redacted]";
        }

        /**
         * Identifies this page's Turn collection.
         *
         * @return the literal {@code turns}
         */
        public String collection() {
            return "turns";
        }
    }

    /**
     * A fixed snapshot page of interaction observations.
     *
     * <p>The copied list preserves input order; interaction references are unique and all entries belong to one Session at the supplied cut.</p>
     */
    final class Interactions implements SnapshotPage {
        private final String snapshotRef;
        private final ReadCut readCut;
        private final List<InteractionView> items;
        private final Optional<String> nextPageRef;

        private Interactions(String snapshotRef, ReadCut readCut, List<InteractionView> items,
                Optional<String> nextPageRef) {
            this.snapshotRef = WireScalars.opaqueRef(snapshotRef, "snapshotRef");
            this.readCut = Objects.requireNonNull(readCut, "readCut");
            this.items = ObservationValues.list(items, 0, 100);
            this.nextPageRef = ObservationValues.ref(nextPageRef);
            this.items.forEach(v -> ObservationValues.interaction(v, readCut));
            ObservationValues.unique(this.items.stream().map(InteractionView::interactionRef).toList());
            ObservationValues.sameSessions(this.items
                .stream()
                .map(v -> v.interactionRef().turnRef().sessionRef())
                .toList());
        }

        /**
         * Creates a bounded interaction page with structural identity and cut checks.
         *
         * @param snapshotRef opaque identity of the original snapshot
         * @param readCut fixed authority prefix and disclosure view
         * @param items zero to 100 non-null observations in snapshot order
         * @param nextPageRef opaque continuation in the same collection, or empty at the end
         * @return immutable interaction page
         */
        public static Interactions of(String snapshotRef, ReadCut readCut, List<InteractionView> items,
                Optional<String> nextPageRef) {
            return new Interactions(snapshotRef, readCut, items, nextPageRef);
        }

        /**
         * Returns the original snapshot identity for this page.
         *
         * @return opaque snapshot reference
         */
        public String snapshotRef() {
            return snapshotRef;
        }

        /**
         * Returns the complete snapshot read cut retained by this page.
         *
         * @return fixed authority prefix and disclosure view
         */
        public ReadCut readCut() {
            return readCut;
        }

        /**
         * Returns the immutable interaction observations in their supplied order.
         *
         * @return bounded immutable item list
         */
        public List<InteractionView> items() {
            return items;
        }

        /**
         * Returns the continuation within the same fixed snapshot collection.
         *
         * @return next-page reference, or empty at the end
         */
        public Optional<String> nextPageRef() {
            return nextPageRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Interactions that && snapshotRef.equals(that.snapshotRef)
                    && readCut.equals(that.readCut) && items.equals(that.items) && nextPageRef.equals(that.nextPageRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(snapshotRef, readCut, items, nextPageRef);
        }

        @Override
        public String toString() {
            return "Interactions[redacted]";
        }

        /**
         * Identifies this page's interaction collection.
         *
         * @return the literal {@code interactions}
         */
        public String collection() {
            return "interactions";
        }
    }
}
