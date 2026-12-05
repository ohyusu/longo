package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.*;
import java.util.Objects;
import java.util.Optional;

/**
 * Frozen read disclosure declaration. Construction validates associations, not current viewer permission.
 * @hidden
 */
public record ReadDisclosureBinding(Kind kind, TurnRef turnRef, ReleaseManifest release, String toolBindingId,
        String resourceSlot, String resourceContractRef, String credentialSlot, Optional<SessionBinding> sessionBinding,
        Optional<String> resourceBindingId, Optional<TargetResource> target) {
    /** Source association whose current disclosure permission must be checked separately. */
    public enum Kind {
        /** The publication explicitly permits disclosure under current Session-owner READ authority. */
        SESSION_OWNER,
        /** Disclosure also depends on the original bound target resource and its current permission. */
        TARGET_RESOURCE
    }
    /**
     * Checks exact publication slots and, when present, the original Session and target-resource binding.
     *
     * @param kind whether the source is governed by Session-owner or target-resource disclosure
     * @param turnRef exact Turn that produced the original read
     * @param release immutable publication declaring the read Tool and resource
     * @param toolBindingId published read Tool binding
     * @param resourceSlot resource slot used by that Tool
     * @param resourceContractRef digest of the original published resource contract
     * @param credentialSlot credential slot shared by the Tool and resource
     * @param sessionBinding original Session binding, present exactly for TARGET_RESOURCE
     * @param resourceBindingId exact resource binding within that Session, present exactly for TARGET_RESOURCE
     * @param target original target resource, present exactly for TARGET_RESOURCE
     * @throws IllegalArgumentException if the supplied associations or identities differ
     */
    public ReadDisclosureBinding {
        Objects.requireNonNull(kind); Objects.requireNonNull(turnRef); Objects.requireNonNull(release);
        toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
        resourceSlot = WireScalars.opaqueRef(resourceSlot, "resourceSlot");
        resourceContractRef = WireScalars.digest(resourceContractRef, "resourceContractRef");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        Objects.requireNonNull(sessionBinding); Objects.requireNonNull(resourceBindingId); Objects.requireNonNull(target);
        resourceBindingId = resourceBindingId.map(id -> WireScalars.opaqueRef(id, "resourceBindingId"));
        if (!(release.toolBindings().get(toolBindingId) instanceof ReadToolBinding tool)
                || !tool.resourceSlot().equals(resourceSlot) || !tool.credentialSlot().equals(credentialSlot)
                || !(release.resourceContracts().get(resourceSlot) instanceof ReadResourceContract contract)
                || !contract.credentialSlot().equals(credentialSlot)
                || !contract.contract().content().digest().equals(resourceContractRef)
                || release.credentialSlots().get(credentialSlot) == null) throw invalid();
        boolean bound = kind == Kind.TARGET_RESOURCE;
        if (sessionBinding.isPresent() != bound || resourceBindingId.isPresent() != bound || target.isPresent() != bound) throw invalid();
        if (bound) {
            SessionBinding session = sessionBinding.orElseThrow();
            ResourceBinding resource = session.resourceBindings().get(resourceBindingId.orElseThrow());
            TargetResource exact = target.orElseThrow();
            if (!session.sessionRef().equals(turnRef.sessionRef()) || !session.releaseRef().equals(release.digest())
                    || resource == null || !resource.resourceSlot().equals(resourceSlot)
                    || !resource.credentialSlot().equals(credentialSlot)
                    || !resource.resolverContractRef().equals(release.credentialSlots().get(credentialSlot).resolverContract().content().digest())
                    || !resource.audience().equals(release.credentialSlots().get(credentialSlot).audience())
                    || !resource.targetAuthorityId().equals(exact.targetAuthorityId()) || !resource.tenantId().equals(exact.tenantId())
                    || !resource.applicationId().equals(exact.applicationId()) || !resource.accountId().equals(exact.accountId())
                    || !resource.namespace().equals(exact.namespace())) throw invalid();
        }
    }
    public String releaseRef() { return release.digest(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Read disclosure binding mismatch"); }
    @Override public String toString() { return "ReadDisclosureBinding[redacted]"; }
}
