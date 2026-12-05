package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import java.io.IOException;
import java.util.Optional;

/**
 * Safe transport/response diagnostic. It never asserts a command was not accepted
 * and never replaces a previously verified receipt or chooses a retry action.
 * @hidden
 */
public final class SessionClientException extends IOException {
    private static final long serialVersionUID = 1L;
    private final Reason reason;
    private final int status;
    private final Optional<ErrorEnvelopeReader.DecodedError> errorDeclaration;

    SessionClientException(Reason reason, int status, Optional<ErrorEnvelopeReader.DecodedError> errorDeclaration) {
        super("Session exchange failed: " + reason);
        this.reason = reason;
        this.status = status;
        this.errorDeclaration = errorDeclaration;
    }

    /**
     * @return input-free failure category
     */
    public Reason reason() {
        return reason;
    }

    /**
     * @return received HTTP status or zero when no complete response was received
     */
    public int status() {
        return status;
    }

    /**
     * @return structural error declarations, without acceptance or recovery proof
     */
    public Optional<ErrorEnvelopeReader.DecodedError> errorDeclaration() {
        return errorDeclaration;
    }

    /**
     * No category is a negative admission proof.
     */
    public enum Reason {
        /**
         * Incomplete transport exchange.
         */
        TRANSPORT,
        /**
         * Response fails the expected strict contract.
         */
        INVALID_REPLY,
        /**
         * A non-success HTTP response, possibly with a parsed error declaration.
         */
        ERROR_REPLY
    }
}
