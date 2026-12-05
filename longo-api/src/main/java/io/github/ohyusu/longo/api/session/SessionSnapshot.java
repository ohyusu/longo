package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.*;

/**
 * An immutable Session manifest at a fixed authority cut and disclosure view.
 *
 * <p>Its collection references and event tail belong to that observation. Expiry
 * bounds retention, while every later read still requires current permission.
 * Constructing the manifest neither reads the authority nor changes lifecycle.</p>
 */
public final class SessionSnapshot {
    private final String snapshotRef;
    private final SessionRef sessionRef;
    private final ReadCut readCut;
    private final Lifecycle lifecycle;
    private final long configRevision;
    private final long historyHead;
    private final Collections collections;
    private final String tailCursor;
    private final Instant expiresAt;

    private SessionSnapshot(String snapshotRef, SessionRef sessionRef, ReadCut readCut, Lifecycle lifecycle,
            long configRevision, long historyHead, Collections collections, String tailCursor, Instant expiresAt) {
        this.snapshotRef = WireScalars.opaqueRef(snapshotRef, "snapshotRef");
        this.sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.configRevision = WireScalars.wideUInt(configRevision, "configRevision");
        this.historyHead = WireScalars.wideUInt(historyHead, "historyHead");
        this.collections = Objects.requireNonNull(collections, "collections");
        this.tailCursor = WireScalars.opaqueRef(tailCursor, "tailCursor");
        this.expiresAt = ObservationValues.instant(expiresAt);
        ObservationValues.scope(sessionRef.scope(), readCut);

        ObservationValues.require(expiresAt.isAfter(readCut.observedAt()));
    }

    /**
     * Creates a snapshot manifest and checks scope association and expiry after observation.
     *
     * @param snapshotRef opaque identity of the retained snapshot
     * @param sessionRef complete Session identity
     * @param readCut fixed authority prefix and disclosure view
     * @param lifecycle Session boundary observed at that cut
     * @param configRevision nonnegative configuration revision in the observation
     * @param historyHead nonnegative committed history head in the observation
     * @param collections fixed command, Turn and interaction collection descriptors
     * @param tailCursor opaque event continuation after the snapshot boundary
     * @param expiresAt snapshot expiry strictly after the observation timestamp
     * @return validated immutable snapshot manifest
     */
    public static SessionSnapshot of(String snapshotRef, SessionRef sessionRef, ReadCut readCut, Lifecycle lifecycle,
            long configRevision, long historyHead, Collections collections, String tailCursor, Instant expiresAt) {
        return new SessionSnapshot(snapshotRef, sessionRef, readCut, lifecycle, configRevision, historyHead, collections,
                tailCursor, expiresAt);
    }

    /**
     * Returns the identity of this retained snapshot.
     *
     * @return opaque snapshot reference
     */
    public String snapshotRef() {
        return snapshotRef;
    }

    /**
     * Returns the Session described by this snapshot.
     *
     * @return complete Session identity
     */
    public SessionRef sessionRef() {
        return sessionRef;
    }

    /**
     * Returns the fixed authority prefix and disclosure view for the manifest.
     *
     * @return snapshot read cut
     */
    public ReadCut readCut() {
        return readCut;
    }

    /**
     * Returns the Session lifecycle observed at the snapshot cut.
     *
     * @return observed Session boundary
     */
    public Lifecycle lifecycle() {
        return lifecycle;
    }

    /**
     * Returns the configuration revision captured by the manifest.
     *
     * @return nonnegative configuration revision
     */
    public long configRevision() {
        return configRevision;
    }

    /**
     * Returns the committed history head captured by the manifest.
     *
     * @return nonnegative committed history head
     */
    public long historyHead() {
        return historyHead;
    }

    /**
     * Returns the fixed collection descriptors associated with this snapshot.
     *
     * @return command, Turn and interaction collections
     */
    public Collections collections() {
        return collections;
    }

    /**
     * Returns the event continuation associated with the snapshot boundary.
     *
     * @return opaque tail cursor
     */
    public String tailCursor() {
        return tailCursor;
    }

    /**
     * Returns the retention expiry declared for this snapshot.
     *
     * @return expiry timestamp
     */
    public Instant expiresAt() {
        return expiresAt;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof SessionSnapshot that && snapshotRef.equals(that.snapshotRef)
                && sessionRef.equals(that.sessionRef) && readCut.equals(that.readCut)
                && lifecycle.equals(that.lifecycle) && configRevision == that.configRevision
                && historyHead == that.historyHead && collections.equals(that.collections)
                && tailCursor.equals(that.tailCursor) && expiresAt.equals(that.expiresAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(snapshotRef, sessionRef, readCut, lifecycle, configRevision, historyHead, collections,
                tailCursor, expiresAt);
    }

    @Override
    public String toString() {
        return "SessionSnapshot[redacted]";
    }

    /**
     * Observed Session admission boundaries, independent of Turn completion.
     */
    public enum Lifecycle {
        /** The observed Session boundary permits new work subject to current admission checks. */ OPEN,
        /** The observed boundary closes new work without proving existing Turns have terminated. */ NEW_WORK_CLOSED,
        /** The observed boundary seals new commands; prior receipt and work facts remain distinct. */ SEALED
    }

    /**
     * The count and first-page identity of one collection in a fixed snapshot.
     */
    public static final class Collection {
        private final long count;
        private final String firstPageRef;

        private Collection(long count, String firstPageRef) {
            this.count = WireScalars.wideUInt(count, "count");
            this.firstPageRef = WireScalars.opaqueRef(firstPageRef, "firstPageRef");
        }

        /**
         * Creates a collection descriptor without reading or authorizing its first page.
         *
         * @param count nonnegative number of entries declared in the fixed collection
         * @param firstPageRef opaque first-page reference, including for an empty collection
         * @return immutable collection descriptor
         */
        public static Collection of(long count, String firstPageRef) {
            return new Collection(count, firstPageRef);
        }

        /**
         * Returns the entry count declared for the complete snapshot collection.
         *
         * @return nonnegative collection count
         */
        public long count() {
            return count;
        }

        /**
         * Returns the opaque first-page reference associated with this collection.
         *
         * @return first-page identity
         */
        public String firstPageRef() {
            return firstPageRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Collection that && count == that.count && firstPageRef.equals(that.firstPageRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(count, firstPageRef);
        }

        @Override
        public String toString() {
            return "Collection[redacted]";
        }
    }

    /**
     * The three separately paged collections belonging to a Session snapshot.
     */
    public static final class Collections {
        private final Collection commands;
        private final Collection turns;
        private final Collection interactions;

        private Collections(Collection commands, Collection turns, Collection interactions) {
            this.commands = Objects.requireNonNull(commands, "commands");
            this.turns = Objects.requireNonNull(turns, "turns");
            this.interactions = Objects.requireNonNull(interactions, "interactions");
        }

        /**
         * Groups the fixed command, Turn and interaction collection descriptors.
         *
         * @param commands command-observation collection
         * @param turns Turn-observation collection
         * @param interactions interaction-observation collection
         * @return immutable collection group
         */
        public static Collections of(Collection commands, Collection turns, Collection interactions) {
            return new Collections(commands, turns, interactions);
        }

        /**
         * Returns the collection of command observations and their original receipts.
         *
         * @return command collection descriptor
         */
        public Collection commands() {
            return commands;
        }

        /**
         * Returns the collection of Turn observations at the snapshot cut.
         *
         * @return Turn collection descriptor
         */
        public Collection turns() {
            return turns;
        }

        /**
         * Returns the collection of interaction observations at the snapshot cut.
         *
         * @return interaction collection descriptor
         */
        public Collection interactions() {
            return interactions;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Collections that && commands.equals(that.commands) && turns.equals(that.turns)
                    && interactions.equals(that.interactions);
        }

        @Override
        public int hashCode() {
            return Objects.hash(commands, turns, interactions);
        }

        @Override
        public String toString() {
            return "Collections[redacted]";
        }
    }
}
