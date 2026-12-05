package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * A bounded page of retained Session events at the requested observation cut. Structural validation grants no authority or execution guarantee.
 */
public final class EventPage {
    private final SessionRef sessionRef;
    private final String viewRef;
    private final ReadCut readCut;
    private final List<SessionEvent> events;
    private final String nextCursor;
    private final long throughSequence;

    private EventPage(SessionRef sessionRef, String viewRef, ReadCut readCut, List<SessionEvent> events,
            String nextCursor, long throughSequence) {
        this.sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
        this.viewRef = WireScalars.opaqueRef(viewRef, "viewRef");
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.events = ObservationValues.list(events, 0, 100);
        this.nextCursor = WireScalars.opaqueRef(nextCursor, "nextCursor");
        this.throughSequence = WireScalars.wideUInt(throughSequence, "throughSequence");
        ObservationValues.scope(sessionRef.scope(), readCut);
        ObservationValues.require(viewRef.equals(readCut.viewRef()));
        long previous = 0;
        for (SessionEvent event : this.events) {
            ObservationValues.require(event.sequence() > previous && event.sequence() <= throughSequence);
            ObservationValues.scope(event.subject().scope(), readCut);
            event
                .subject()
                .targetSession()
                .ifPresent(s -> ObservationValues.require(s.equals(sessionRef)));
            ObservationValues.revision(event.revision(), readCut);
            previous = event.sequence();
        }
    }

    /**
     * Creates a bounded event page and checks scope, view, revision and increasing sequence consistency.
     *
     * @param sessionRef complete Session identity owning the event stream
     * @param viewRef observation view matching the read cut
     * @param readCut authority prefix containing every event revision
     * @param events zero to 100 events in strictly increasing sequence order
     * @param nextCursor opaque cursor for subsequent event reads
     * @param throughSequence nonnegative coverage boundary at or after every supplied event
     * @return immutable event page with declared coverage
     */
    public static EventPage of(SessionRef sessionRef, String viewRef, ReadCut readCut, List<SessionEvent> events,
            String nextCursor, long throughSequence) {
        return new EventPage(sessionRef, viewRef, readCut, events, nextCursor, throughSequence);
    }

    /**
     * Returns the complete Session identity owning this observation.
     *
     * @return the complete Session identity owning this observation
     */
    public SessionRef sessionRef() {
        return sessionRef;
    }

    /**
     * Returns the original authority observation view.
     *
     * @return the original authority observation view
     */
    public String viewRef() {
        return viewRef;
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
     * Returns the immutable events in strictly increasing sequence order.
     *
     * @return the immutable events in strictly increasing sequence order
     */
    public List<SessionEvent> events() {
        return events;
    }

    /**
     * Returns the opaque continuation cursor for subsequent event reads.
     *
     * @return the opaque continuation cursor for subsequent event reads
     */
    public String nextCursor() {
        return nextCursor;
    }

    /**
     * Returns the nonnegative event sequence through which coverage is declared.
     *
     * @return the nonnegative event sequence through which coverage is declared
     */
    public long throughSequence() {
        return throughSequence;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof EventPage that && sessionRef.equals(that.sessionRef) && viewRef.equals(that.viewRef)
                && readCut.equals(that.readCut) && events.equals(that.events) && nextCursor.equals(that.nextCursor)
                && throughSequence == that.throughSequence;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sessionRef, viewRef, readCut, events, nextCursor, throughSequence);
    }

    @Override
    public String toString() {
        return "EventPage[redacted]";
    }
}
