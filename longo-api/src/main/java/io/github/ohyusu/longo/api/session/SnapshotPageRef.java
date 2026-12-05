package io.github.ohyusu.longo.api.session;

import java.util.Locale;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Optional;

/**
 * Fixed manifest/page association, including the full Session and disclosure cut.
 */
public final class SnapshotPageRef {
    /**
     * Selects one of the three collections in a fixed Session snapshot.
     */
    public enum Collection {
        /** Command observations, including original admission receipts. */ COMMANDS,
        /** Turn observations at the snapshot's fixed cut. */ TURNS,
        /** Interaction observations at the snapshot's fixed cut. */ INTERACTIONS
    }

    private final SessionRef sessionRef;
    private final String snapshotRef, token;
    private final ReadCut readCut;
    private final Collection collection;

    private SnapshotPageRef(SessionRef session, String snapshot, ReadCut cut, Collection collection, String token) {
        this.sessionRef = session;
        this.snapshotRef = snapshot;
        this.readCut = cut;
        this.collection = collection;
        this.token = WireScalars.opaqueRef(token, "pageRef");
    }

    /**
     * Derives the first-page reference from the selected original manifest collection.
     *
     * <p>The complete Session, snapshot and read cut are retained; no page token is
     * decoded or turned into an authorization grant.</p>
     *
     * @param snapshot original immutable Session snapshot
     * @param collection collection whose first page is requested
     * @return page reference bound to the supplied manifest
     */
    public static SnapshotPageRef first(SessionSnapshot snapshot, Collection collection) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(collection, "collection");
        var selected = switch (collection) {
            case COMMANDS -> snapshot.collections().commands();
            case TURNS -> snapshot.collections().turns();
            case INTERACTIONS -> snapshot.collections().interactions();
        };
        return new SnapshotPageRef(snapshot.sessionRef(), snapshot.snapshotRef(), snapshot.readCut(), collection,
                selected.firstPageRef());
    }

    /**
     * Returns the complete Session identity retained from the manifest.
     *
     * @return Session reference
     */
    public SessionRef sessionRef() {
        return sessionRef;
    }

    /**
     * Returns the fixed snapshot identity retained from the manifest.
     *
     * @return opaque snapshot reference
     */
    public String snapshotRef() {
        return snapshotRef;
    }

    /**
     * Returns the full read cut retained from the manifest.
     *
     * @return fixed authority prefix and disclosure view
     */
    public ReadCut readCut() {
        return readCut;
    }

    /**
     * Returns which snapshot collection this reference addresses.
     *
     * @return collection discriminator
     */
    public Collection collection() {
        return collection;
    }

    /**
     * Returns the authority-supplied page token without decoding it.
     *
     * @return opaque page token
     */
    public String token() {
        return token;
    }

    /**
     * Rejects a page whose snapshot, full read cut or collection differs from this reference.
     *
     * @param page page to associate with this original manifest
     * @throws IllegalArgumentException if any required page association differs
     */
    public void requirePage(SnapshotPage page) {
        if (!snapshotRef.equals(page.snapshotRef()) || !readCut.equals(page.readCut())
                || !collection.name().toLowerCase(Locale.ROOT).equals(page.collection())) {
            throw new IllegalArgumentException("Snapshot page association mismatch");
        }
    }

    /**
     * Derives a continuation only after checking the page's snapshot association.
     *
     * @param page page obtained for this fixed snapshot collection
     * @return next reference preserving the original manifest, or empty at the end
     */
    public Optional<SnapshotPageRef> next(SnapshotPage page) {
        requirePage(page);
        return page
            .nextPageRef()
            .map(ref -> new SnapshotPageRef(sessionRef, snapshotRef, readCut, collection, ref));
    }

    @Override
    public String toString() {
        return "SnapshotPageRef[redacted]";
    }
}
