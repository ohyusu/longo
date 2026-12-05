package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Set;

/**
 * Current identity supplied by a trusted authenticator, with immutable current permissions.
 * This public authentication value records the supplied identity and permissions.
 * Construction validates the value shape; the authenticator establishes the credential
 * and owner binding, and the original authority checks each requested operation.
 *
 * @param tenant exact registered tenant identity
 * @param application exact registered application identity
 * @param actor stable issuer, subject and kind independent of credential rotation
 * @param ownerBindingRef digest identifying the trusted retained owner binding
 * @param permissions current authorized operations, copied into an immutable set
 */
public record SessionPrincipal(String tenant, String application, IntentActor actor, String ownerBindingRef,
        Set<Permission> permissions) {
    /**
     * Exact actions checked again at the domain authority boundary.
     */
    public enum Permission {
        /**
         * Submit a create-Session command in the registered parent scope.
         */
        CREATE_SESSION,
        /** Request a history fork; original CREATE_SESSION and source READ checks remain separate. */
        FORK_SESSION,
        /**
         * Submit new Turn work to an owned Session.
         */
        SUBMIT,
        /** Contribute a sourced assertion to the explicitly enabled shared Memory scope. */
        CONTRIBUTE_MEMORY,
        /** Prepare Context from currently authorized sources under a Host policy. */
        PREPARE_CONTEXT,
        /** Cancel future actions for an owned original Context preparation. */
        CANCEL_CONTEXT_WORK,
        /** Adopt exact Context candidates at a lawful future Step. */
        USE_CONTEXT,
        /** Adopt Memory for new work under current authority; historical observations require READ. */
        USE_MEMORY,
        /** Revoke one source for Memory use without erasing original conversation facts. */
        REVOKE_MEMORY_SOURCE,
        /** Admit required child work under one exact parent Turn. */
        SUBMIT_CHILD,
        /** Settle exact unresolved child work without implying physical stop. */
        SETTLE_CHILD_WORK,
        /**
         * Submit a version-checked Session configuration update.
         */
        UPDATE_SESSION,
        /**
         * Submit a cancellation command targeting one exact Turn.
         */
        CANCEL_TURN,
        /**
         * Submit a pause command that adds a user pause cause to one exact Turn.
         */
        PAUSE_TURN,
        /**
         * Submit a resume command targeting one exact user pause cause.
         */
        RESUME_TURN,
        /**
         * Submit a response to one exact interaction.
         */
        RESPOND,
        /**
         * Submit a command to close the Session to new work.
         */
        CLOSE_NEW_WORK,
        /**
         * Submit a command to seal further Session commands.
         */
        SEAL_COMMANDS,
        /**
         * Read authorized scope and Session observations or public materials.
         */
        READ
    }

    /**
     * Creates an immutable current authentication result.
     * @param tenant exact registered tenant identity
     * @param application exact registered application identity
     * @param actor stable issuer, subject and kind independent of credential rotation
     * @param ownerBindingRef trusted retained owner binding, not a credential digest
     * @param permissions current authorized operations
     */
    public SessionPrincipal {
        tenant = WireScalars.opaqueRef(tenant, "tenant");
        application = WireScalars.opaqueRef(application, "application");
        Objects.requireNonNull(actor, "actor");
        ownerBindingRef = WireScalars.digest(ownerBindingRef, "ownerBindingRef");
        permissions = Set.copyOf(Objects.requireNonNull(permissions, "permissions"));
    }

    /**
     * Checks complete stable ownership without comparing rotating credentials or current permissions.
     * @param other current authenticated identity
     * @return whether both refer to the same complete owner
     */
    public boolean sameOwner(SessionPrincipal other) {
        return other != null && tenant.equals(other.tenant) && application.equals(other.application)
                && actor.equals(other.actor) && ownerBindingRef.equals(other.ownerBindingRef);
    }

    @Override
    public String toString() {
        return "SessionPrincipal[redacted]";
    }
}
