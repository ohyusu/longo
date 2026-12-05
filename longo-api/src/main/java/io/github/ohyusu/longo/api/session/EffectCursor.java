package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Optional;

/**
 * Typed fixed-cut effect cursor. The opaque token is never decoded, and another Turn cannot silently replace its target.
 */
public final class EffectCursor {
    private final TurnRef turnRef;
    private final ReadCut readCut;
    private final String collectionRef, token;

    private EffectCursor(TurnRef turn, ReadCut cut, String collection, String token) {
        this.turnRef = Objects.requireNonNull(turn, "turn");
        this.readCut = Objects.requireNonNull(cut, "cut");
        this.collectionRef = WireScalars.opaqueRef(collection, "collectionRef");
        this.token = WireScalars.opaqueRef(token, "cursor");
        if (!turn.sessionRef().scope().equals(cut.scope())) {
            throw new IllegalArgumentException("Cursor scope mismatch");
        }
    }

    /**
     * Starts paging the effect collection at the exact Turn response cut.
     *
     * @param response observed Turn and its declared effect collection
     * @return cursor retaining the original Turn, collection and read cut
     */
    public static EffectCursor first(TurnResponse response) {
        Objects.requireNonNull(response, "response");
        String ref = response.turn().effects().collectionRef();
        return new EffectCursor(response.turn().turnRef(), response.readCut(), ref, ref);
    }

    /**
     * Returns the complete original Turn identity.
     *
     * @return the complete original Turn identity
     */
    public TurnRef turnRef() {
        return turnRef;
    }

    /**
     * Returns the original fixed authority read cut.
     *
     * @return the original fixed authority read cut
     */
    public ReadCut readCut() {
        return readCut;
    }

    /**
     * Returns the opaque identity of the original effect collection.
     *
     * @return the opaque identity of the original effect collection
     */
    public String collectionRef() {
        return collectionRef;
    }

    /**
     * Returns the opaque continuation token without decoding it.
     *
     * @return the opaque continuation token without decoding it
     */
    public String token() {
        return token;
    }

    /**
     * Requires the page to retain this collection and the same authority prefix.
     *
     * @param page effect page to compare against this cursor
     * @throws IllegalArgumentException if the collection or read prefix differs
     */
    public void requirePage(EffectPage page) {
        if (!collectionRef.equals(page.collectionRef()) || !readCut.samePrefix(page.readCut())) {
            throw new IllegalArgumentException("Page does not match cursor cut");
        }
    }

    /**
     * Advances only within the original Turn, collection and fixed read cut.
     *
     * @param page matching page whose continuation is to be retained
     * @return next cursor, or empty when the page has no continuation
     */
    public Optional<EffectCursor> next(EffectPage page) {
        requirePage(page);
        return page
            .nextPageRef()
            .map(ref -> new EffectCursor(turnRef, readCut, collectionRef, ref));
    }

    @Override
    public String toString() {
        return "EffectCursor[redacted]";
    }
}
