package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * First-party transport seam. Implementations use the registered domain's existing authority;
 * this interface owns no command ledger, worker or execution state.
 * @hidden
 */
@FunctionalInterface
public interface SessionEndpoint {
    /**
     * Handles one authenticated, framed request with current authority rechecks.
     * @param principal authenticated stable routing identity
     * @param request exact route and bounded original JSON, without semantic normalization
     * @param currentAuthority revalidates the original credential and same owner on each test
     * @return explicit status and complete JSON bytes
     */
    Response handle(SessionPrincipal principal, Request request,
            Predicate<SessionPrincipal.Permission> currentAuthority);

    /**
     * Closed first-party operations adapted from D2 routes. @hidden
     */
    enum Operation {
        /**
         * Read the parent creation-scope cut, receipt coverage and supported profiles.
         */
        CREATION_SCOPE,
        /**
         * Admit a create-Session command in the supplied parent scope.
         */
        CREATE_SESSION,
        /** Derive a Session through the original parent creation scope and key. */
        FORK_SESSION,
        /**
         * Look up an original create-Session command by parent scope and command key.
         */
        CREATION_COMMAND,
        /**
         * Admit new Turn work to the addressed Session.
         */
        SUBMIT,
        /** Contribute one sourced assertion through the original Session command authority. */
        CONTRIBUTE_MEMORY,
        /** Prepare a bounded Context operation under the original Session command authority. */
        PREPARE_CONTEXT,
        /** Close future actions for one exact Context preparation; does not prove physical stop. */
        CANCEL_CONTEXT_WORK,
        /** Read one original Context preparation and its retained execution/adoption facts. */
        CONTEXT_WORK,
        /** Read independent Context and committed-history revisions without starting work. */
        CONTEXT_STATE,
        /** Revoke one source for Memory use through the original Session command authority. */
        REVOKE_MEMORY_SOURCE,
        /** Observe the bounded shared Memory scope through the addressed Session. */
        MEMORY,
        /** Admit required child work under the addressed parent Turn. */
        SUBMIT_CHILD,
        /** Settle exact unresolved work under the addressed parent Turn. */
        SETTLE_CHILD_WORK,
        /** Read one original child-work command in the addressed parent Session. */
        CHILD_WORK,
        /**
         * Admit a conditional configuration update for the addressed Session.
         */
        UPDATE_SESSION,
        /**
         * Read the addressed Session's configuration snapshot and content identity.
         */
        CONFIGURATION,
        /**
         * Admit a cancellation command targeting the addressed Turn.
         */
        CANCEL_TURN,
        /**
         * Admit a command requesting a user pause cause for the addressed Turn.
         */
        PAUSE_TURN,
        /**
         * Admit a command requesting release of the exact user pause cause named in its body.
         */
        RESUME_TURN,
        /**
         * Read the addressed Turn's current pause gate, causes and source observation.
         */
        PAUSE_STATE,
        /**
         * Look up the original command view by Session scope and command key.
         */
        COMMAND,
        /**
         * Read the addressed Turn's independent progress and outcome observations.
         */
        TURN,
        /** Read an optional transient model text preview under the original Turn authority. */
        MODEL_PROGRESS,
        /**
         * Read the addressed interaction and its current response state.
         */
        INTERACTION,
        /**
         * Admit a response command for the addressed interaction.
         */
        RESPOND,
        /**
         * Admit a command requesting closure of the addressed Session to new work.
         */
        CLOSE_NEW_WORK,
        /**
         * Admit a command requesting that further commands in the addressed Session be sealed.
         */
        SEAL_COMMANDS,
        /**
         * Read a bounded Session snapshot manifest and its collection references.
         */
        SNAPSHOT,
        /**
         * Read one page belonging to the addressed snapshot and page identities.
         */
        SNAPSHOT_PAGE,
        /**
         * Read a bounded Session event page using the original cursor query.
         */
        EVENTS,
        /**
         * Read a bounded page of the addressed Turn's output references.
         */
        OUTPUTS,
        /**
         * Read a bounded page of the addressed Turn's effect observations.
         */
        EFFECTS,
        /**
         * Read exact public material through the authority's authorized material index.
         */
        MATERIAL
    }

    /**
     * Original framed request. Missing route components remain absent, never synthesized.
     *
     * @param operation exact matched route operation
     * @param scope expected command authority scope, absent only where the route supplies none
     * @param key original command key, excluded from logs and output
     * @param sessionId optional path Session identity
     * @param turnId optional path Turn identity
     * @param interactionId optional path interaction identity
     * @param snapshotId optional path snapshot identity
     * @param pageId optional path page identity
     * @param materialRef optional public material digest whose access still requires authority checks
     * @param body complete original strictly parsed JSON object for POST or PATCH
     * @param query optional exact raw query retaining opaque observation tokens
     * @param contextCommandId original Context preparation identity from the read route
     * @param childCommandId original child-work command identity from the read route
     */
    record Request(Operation operation, Optional<String> scope, Optional<String> key, Optional<String> sessionId,
            Optional<String> turnId, Optional<String> interactionId, Optional<String> snapshotId,
            Optional<String> pageId, Optional<String> materialRef, Optional<RawJsonDocument> body,
            Optional<String> query, Optional<String> childCommandId, Optional<String> contextCommandId) {
        /**
         * Retains the matched operation and non-null optional containers without normalizing their values.
         * The transport and domain authority remain responsible for route semantics and current permission checks.
         *
         * @param operation exact matched route operation
         * @param scope expected command authority scope, absent only where the route supplies none
         * @param key original command key, excluded from logs and output
         * @param sessionId optional path Session identity
         * @param turnId optional path Turn identity
         * @param interactionId optional path interaction identity
         * @param snapshotId optional path snapshot identity
         * @param pageId optional path page identity
         * @param materialRef optional public material digest whose access still requires authority checks
         * @param body complete original strictly parsed JSON object for POST or PATCH
         * @param query optional exact raw query retaining opaque observation tokens
         * @param contextCommandId original Context preparation identity from the read route
         * @param childCommandId original child-work command identity from the read route
         */
        public Request {
            Objects.requireNonNull(operation, "operation");
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(turnId, "turnId");
            Objects.requireNonNull(interactionId, "interactionId");
            Objects.requireNonNull(materialRef, "materialRef");
            Objects.requireNonNull(snapshotId, "snapshotId");
            Objects.requireNonNull(pageId, "pageId");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(query, "query");
            Objects.requireNonNull(childCommandId, "childCommandId");
            Objects.requireNonNull(contextCommandId, "contextCommandId");
        }

        /**
         * Retains existing routes without a Context work identity.
         *
         * @param operation exact matched route operation
         * @param scope expected command authority scope, absent where the route supplies none
         * @param key original command key
         * @param sessionId optional path Session identity
         * @param turnId optional path Turn identity
         * @param interactionId optional path interaction identity
         * @param snapshotId optional path snapshot identity
         * @param pageId optional path page identity
         * @param materialRef optional public material digest, still subject to authority checks
         * @param body complete original strictly parsed JSON object for POST or PATCH
         * @param query optional exact raw query retaining opaque observation tokens
         * @param childCommandId original child-work command identity from the read route
         */
        public Request(Operation operation, Optional<String> scope, Optional<String> key, Optional<String> sessionId,
                Optional<String> turnId, Optional<String> interactionId, Optional<String> snapshotId,
                Optional<String> pageId, Optional<String> materialRef, Optional<RawJsonDocument> body,
                Optional<String> query, Optional<String> childCommandId) {
            this(operation,scope,key,sessionId,turnId,interactionId,snapshotId,pageId,materialRef,body,query,childCommandId,Optional.empty());
        }

        /**
         * Retains the existing request construction for routes without a child-work identity.
         *
         * @param operation exact matched route operation
         * @param scope expected command authority scope, absent where the route supplies none
         * @param key original command key
         * @param sessionId optional path Session identity
         * @param turnId optional path Turn identity
         * @param interactionId optional path interaction identity
         * @param snapshotId optional path snapshot identity
         * @param pageId optional path page identity
         * @param materialRef optional public material digest, still subject to authority checks
         * @param body complete original strictly parsed JSON object for POST or PATCH
         * @param query optional exact raw query retaining opaque observation tokens
         */
        public Request(Operation operation, Optional<String> scope, Optional<String> key, Optional<String> sessionId,
                Optional<String> turnId, Optional<String> interactionId, Optional<String> snapshotId,
                Optional<String> pageId, Optional<String> materialRef, Optional<RawJsonDocument> body,
                Optional<String> query) {
            this(operation, scope, key, sessionId, turnId, interactionId, snapshotId, pageId, materialRef, body,
                    query, Optional.empty());
        }

        @Override
        public String toString() {
            return "ManagedRequest[redacted]";
        }
    }

    /**
     * Complete response body. Returning it never grants permission to execute another command.
     * @param status HTTP status, with 202 reserved for original admission
     * @param body bounded complete JSON response bytes
     */
    record Response(int status, byte[] body) {
        /**
         * Validates the HTTP status and response byte bound, then copies the supplied body.
         * The authority supplies the body's meaning; this constructor does not parse its JSON.
         *
         * @param status HTTP status from 200 through 599
         * @param body complete response body containing from one byte through 16 MiB
         * @throws IllegalArgumentException when the status or body length is outside its bound
         */
        public Response {
            if (status < 200 || status > 599) {
                throw new IllegalArgumentException("Invalid HTTP status");
            }
            Objects.requireNonNull(body, "body");
            if (body.length < 1 || body.length > 16 * 1024 * 1024) {
                throw new IllegalArgumentException("Managed response exceeds the transport bound");
            }
            body = body.clone();
        }

        /**
         * Returns a defensive copy of the complete response bytes.
         *
         * @return copied bytes preserving the response body exactly
         */
        @Override
        public byte[] body() {
            return body.clone();
        }

        @Override
        public String toString() {
            return "ManagedResponse[redacted]";
        }
    }
}
