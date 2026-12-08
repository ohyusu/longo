package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import java.util.Objects;
import java.util.Optional;

/**
 * Passive read failure; never changes a previously verified receipt or sends business cancellation.
 */
public final class ReadFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Classifies why a passive read could not return a usable observation.
     */
    public enum Reason {
        /** The transport did not yield a usable reply; prior command acceptance remains unchanged. */ TRANSPORT,
        /** The reply failed the required syntax or association checks. */ INVALID_REPLY,
        /** The authority returned an error declaration for this read. */ AUTHORITY_ERROR,
        /** The borrowed Session handle has been detached locally. */ DETACHED,
        /** The owning access implementation has been closed. */ CLOSED,
        /** The read exceeded its configured response-byte limit. */ BYTE_LIMIT,
        /** The fixed observation page exceeded the caller's maximum number of items. */ ITEM_LIMIT
    }

    /**
     * Classification of the failed passive read.
     */
    private final Reason reason;
    /**
     * Optional authority declaration accompanying the failed passive read.
     */
    private final Optional<ErrorInfo> declaration;

    private ReadFailure(Reason reason, Optional<ErrorInfo> declaration) {
        super("Session observation failed: " + reason);
        this.reason = Objects.requireNonNull(reason, "reason");
        this.declaration = Objects.requireNonNull(declaration, "declaration");
    }

    /**
     * Creates a passive read failure without an authority error declaration.
     *
     * @param reason non-null failure classification
     * @return failure that does not change command or business state
     */
    public static ReadFailure of(Reason reason) {
        return new ReadFailure(reason, Optional.empty());
    }

    /**
     * Creates a passive read failure carrying the supplied error declaration.
     *
     * <p>This factory does not authenticate the declaration or reinterpret an earlier
     * command receipt.</p>
     *
     * @param reason non-null failure classification
     * @param declaration non-null error declaration associated with the read
     * @return failure retaining both supplied values
     */
    public static ReadFailure of(Reason reason, ErrorInfo declaration) {
        return new ReadFailure(reason, Optional.of(declaration));
    }

    /**
     * Returns the reason this read did not produce a usable observation.
     *
     * @return failure classification
     */
    public Reason reason() {
        return reason;
    }

    /**
     * Returns the authority error declaration when one accompanied the read failure.
     *
     * @return supplied declaration, or empty when unavailable
     */
    public Optional<ErrorInfo> errorDeclaration() {
        return declaration;
    }
}
