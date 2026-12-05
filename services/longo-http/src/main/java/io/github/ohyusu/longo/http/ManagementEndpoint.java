package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.management.ManagementValues;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Thin first-party management transport seam. The implementation uses its registered source authority. @hidden
 */
@FunctionalInterface
public interface ManagementEndpoint {
    /**
     * Handles one authenticated management request through the registered source authority.
     * Implementations recheck current permission at the authority boundary before reading or replacing policy.
     *
     * @param principal trusted domain and stable actor resolved by the management authenticator
     * @param request exact framed operation, original key, parsed body and optional release identity
     * @param currentAuthority revalidates the original credential, stable identity and requested current permission
     * @return explicit HTTP status and complete management response bytes
     */
    Response handle(ManagementPrincipal principal, Request request,
            Predicate<ManagementPrincipal.Permission> currentAuthority);

    /**
     * Closed management operations routed to the registered domain authority.
     */
    enum Operation {
        /**
         * Read the current committed release-admission policy.
         */
        CURRENT_POLICY,
        /**
         * Conditionally replace the release-admission policy under the original command key.
         */
        REPLACE_POLICY,
        /**
         * Look up an original management receipt in the current domain and stable actor's key scope.
         */
        COMMAND,
        /**
         * Read a bounded dependency observation for an exact release digest, without retirement authority.
         */
        RELEASE_DEPENDENCIES,
        /** Read the current execution eligibility of an exact release. */
        RELEASE_EXECUTION_ELIGIBILITY,
        /** Revoke execution eligibility under its independent revision and original command key. */
        REVOKE_RELEASE_EXECUTION
    }

    /**
     * Immutable management request with operation-specific framing checked at construction.
     * The current principal supplies its domain and actor; these fields do not establish authorization.
     *
     * @param operation exact management route operation
     * @param key original command key, present only for a management mutation or command lookup
     * @param body complete strictly parsed mutation body, present only for a management mutation
     * @param releaseRef exact release digest, present only for release observation
     */
    record Request(Operation operation, Optional<String> key, Optional<RawJsonDocument> body,
            Optional<String> releaseRef) {
        /**
         * Builds a policy or command request with no release dependency target.
         *
         * @param operation exact management route operation
         * @param key original command key, present only for a management mutation or command lookup
         * @param body complete strictly parsed mutation body, present only for a management mutation
         * @throws IllegalArgumentException when the operation requires a release reference or its framing is invalid
         */
        public Request(Operation operation, Optional<String> key, Optional<RawJsonDocument> body) {
            this(operation, key, body, Optional.empty());
        }

        /**
         * Validates the command key, release digest, operation-specific field presence and original body bound.
         *
         * @param operation exact management route operation
         * @param key original command key, present only for a management mutation or command lookup
         * @param body complete strictly parsed mutation body, present only for a management mutation
         * @param releaseRef exact release digest, present only for release observation
         * @throws IllegalArgumentException when the key, digest, body bound or field combination is invalid
         */
        public Request {
            Objects.requireNonNull(operation, "operation");
            key = Objects.requireNonNull(key, "key").map(ManagementValues::commandKey);
            body = Objects.requireNonNull(body, "body");
            releaseRef = Objects
                .requireNonNull(releaseRef, "releaseRef")
                .map(value -> WireScalars.digest(value, "releaseRef"));
            boolean mutation = operation == Operation.REPLACE_POLICY
                    || operation == Operation.REVOKE_RELEASE_EXECUTION;
            boolean releaseRead = operation == Operation.RELEASE_DEPENDENCIES
                    || operation == Operation.RELEASE_EXECUTION_ELIGIBILITY;
            if (key.isPresent() != (mutation || operation == Operation.COMMAND)
                    || body.isPresent() != mutation
                    || releaseRef.isPresent() != releaseRead
                    || body.isPresent() && body.orElseThrow().byteLength() > ManagementCodec.MAX_BYTES) {
                throw new IllegalArgumentException("Invalid management request framing");
            }
        }

        @Override
        public String toString() {
            return "ManagementRequest[redacted]";
        }
    }

    /**
     * Complete bounded management response with defensively copied bytes.
     * Its semantic admission knowledge is supplied by the domain authority.
     *
     * @param status HTTP status from 200 through 599
     * @param body nonempty complete response bytes within {@link ManagementCodec#MAX_BYTES}
     */
    record Response(int status, byte[] body) {
        /**
         * Copies the non-null body and checks its bound and the HTTP status range.
         *
         * @param status HTTP status from 200 through 599
         * @param body complete response bytes within the management material bound
         * @throws IllegalArgumentException when the status or body length is outside its bound
         */
        public Response {
            if (status < 200 || status > 599) {
                throw new IllegalArgumentException("Invalid management HTTP status");
            }
            body = Objects.requireNonNull(body, "body").clone();
            if (body.length == 0 || body.length > ManagementCodec.MAX_BYTES) {
                throw new IllegalArgumentException("Management response exceeds its bound");
            }
        }

        /**
         * Returns a defensive copy of the complete management response body.
         *
         * @return copied response bytes without normalization
         */
        @Override
        public byte[] body() {
            return body.clone();
        }

        @Override
        public String toString() {
            return "ManagementResponse[redacted]";
        }
    }
}
