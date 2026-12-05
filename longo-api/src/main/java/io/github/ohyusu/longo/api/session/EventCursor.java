package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Opaque event cursor and observed provenance; construction never decodes authority tokens.
 */
public final class EventCursor {
    private final SessionRef sessionRef;
    private final String viewRef, token;
    private final OptionalLong throughSequence;

    private EventCursor(SessionRef session, String view, String token, OptionalLong through) {
        this.sessionRef = Objects.requireNonNull(session, "sessionRef");
        this.viewRef = WireScalars.opaqueRef(view, "viewRef");
        this.token = WireScalars.opaqueRef(token, "cursor");
        this.throughSequence = Objects.requireNonNull(through, "throughSequence");
        through.ifPresent(sequence -> WireScalars.wideUInt(sequence, "throughSequence"));
    }

    /**
     * Starts event continuation from an observed Session snapshot's opaque tail cursor.
     *
     * @param snapshot Session snapshot supplying the original identity, view and tail cursor
     * @return cursor with no locally observed through-sequence yet
     */
    public static EventCursor after(SessionSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        return new EventCursor(snapshot.sessionRef(), snapshot.readCut().viewRef(), snapshot.tailCursor(),
                OptionalLong.empty());
    }

    /**
     * Restores the exact cursor fields saved by an event consumer for the original authority.
     * Subsequent reads check Session, view and sequence continuity and remain subject to
     * current authorization, cursor expiry and event retention.
     *
     * @param sessionRef complete Session identity from the saved cursor
     * @param viewRef original disclosure view from the saved cursor
     * @param token opaque continuation token issued by that authority
     * @param throughSequence saved coverage boundary, empty for the original snapshot tail
     * @return structurally validated continuation for the next event read
     */
    public static EventCursor restore(SessionRef sessionRef, String viewRef, String token, OptionalLong throughSequence) {
        return new EventCursor(sessionRef, viewRef, token, throughSequence);
    }

    /**
     * Returns the complete Session identity whose events are being read.
     *
     * @return the complete Session identity whose events are being read
     */
    public SessionRef sessionRef() {
        return sessionRef;
    }

    /**
     * Returns the original observation view identity.
     *
     * @return the original observation view identity
     */
    public String viewRef() {
        return viewRef;
    }

    /**
     * Returns the opaque event continuation token without decoding it.
     *
     * @return the opaque event continuation token without decoding it
     */
    public String token() {
        return token;
    }

    /**
     * Returns the last observed coverage sequence, absent before the first page.
     *
     * @return the last observed coverage sequence, absent before the first page
     */
    public OptionalLong throughSequence() {
        return throughSequence;
    }

    /**
     * Checks Session and view identity and rejects backward event coverage.
     *
     * @param page event page to validate against the retained cursor
     * @throws IllegalArgumentException if identity differs or coverage or event sequences move backwards
     */
    public void requirePage(EventPage page) {
        if (!sessionRef.equals(page.sessionRef()) || !viewRef.equals(page.viewRef())) {
            throw new IllegalArgumentException("Event page identity mismatch");
        }
        if (throughSequence.isPresent()) {
            long prior = throughSequence.getAsLong();
            if (page.throughSequence() < prior || page.events().stream().anyMatch(event -> event.sequence() <= prior)) {
                throw new IllegalArgumentException("Event coverage moved backwards");
            }
        }
    }

    /**
     * Retains the next opaque event cursor after checking identity and monotonic coverage.
     *
     * @param page matching page with its next cursor and covered-through sequence
     * @return continuation bound to the same Session and view
     */
    public EventCursor next(EventPage page) {
        requirePage(page);
        return new EventCursor(sessionRef, viewRef, page.nextCursor(), OptionalLong.of(page.throughSequence()));
    }

    @Override
    public String toString() {
        return "EventCursor[redacted]";
    }
}
