package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Set;

/**
 * Current trusted management identity, separate from business Session permissions.
 * The authenticator supplies trust; construction validates identifiers and copies the permission set.
 *
 * @param tenant exact registered tenant identity
 * @param application exact registered application identity
 * @param actor stable issuer, subject and kind independent of credential rotation
 * @param permissions current management operations, copied into an immutable set
 */
public record ManagementPrincipal(String tenant, String application, IntentActor actor, Set<Permission> permissions) {
    /**
     * Management actions checked separately from business Session operations.
     */
    public enum Permission {
        /**
         * Read current publication policy, original management receipts and release dependencies.
         */
        READ_OPERATIONS,
        /**
         * Submit a conditional replacement of the release-admission publication policy.
         */
        UPDATE_PUBLICATION_POLICY,
        /**
         * Permanently revoke new execution admission and result adoption for an exact release.
         */
        REVOKE_RELEASE_EXECUTION,
        /** Inspect the original Tool payload for an independently authorized business resource. */
        INSPECT_RECOVERY_PAYLOAD,
        /** Query trusted original-operation proof and reconcile its original native Effect. */
        RECONCILE_TOOL_RESULT
    }

    /**
     * Validates the trusted domain identifiers and retains an immutable current permission snapshot.
     *
     * @param tenant exact registered tenant identity
     * @param application exact registered application identity
     * @param actor stable actor supplied by the authenticator
     * @param permissions current authorized management operations
     */
    public ManagementPrincipal {
        tenant = WireScalars.opaqueRef(tenant, "tenant");
        application = WireScalars.opaqueRef(application, "application");
        actor = Objects.requireNonNull(actor, "actor");
        permissions = Set.copyOf(Objects.requireNonNull(permissions, "permissions"));
    }

    /**
     * Compares the original domain and stable actor while allowing credential or permission rotation.
     * A matching identity still requires a separate check of the requested current permission.
     *
     * @param other newly authenticated identity, or {@code null} if none is available
     * @return whether tenant, application and actor all match; {@code false} for {@code null}
     */
    public boolean sameIdentity(ManagementPrincipal other) {
        return other != null && tenant.equals(other.tenant) && application.equals(other.application)
                && actor.equals(other.actor);
    }

    @Override
    public String toString() {
        return "ManagementPrincipal[redacted]";
    }
}
