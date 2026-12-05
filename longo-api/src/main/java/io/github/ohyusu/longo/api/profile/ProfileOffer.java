package io.github.ohyusu.longo.api.profile;

import java.util.ArrayList;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.List;

/**
 * Immutable first-party ProfileOffer value; structural validity grants no authority.
 * Unknown profile and guarantee identifiers remain advertisements. Capabilities use the closed typed vocabulary;
 * guarantee order is retained, while capabilities must be unique and canonically ordered.
 */
public final class ProfileOffer {
    private final String id;
    private final List<EffectiveProfile.Capability> capabilities;
    private final List<GuaranteeRef> guarantees;

    private ProfileOffer(String id, List<EffectiveProfile.Capability> capabilities, List<GuaranteeRef> guarantees) {
        this.id = WireScalars.unicode(id, "id", 160);
        this.capabilities = EffectiveProfileContracts.capabilities(capabilities);
        this.guarantees = copyGuarantees(guarantees);
        if (id.isEmpty()) {
            throw new IllegalArgumentException("Profile offer identity is invalid");
        }
    }

    /**
     * Creates the exact value without filling defaults or authenticating references.
     * @param id exact id value
     * @param capabilities exact ordered capability declaration
     * @param guarantees exact guarantees value
     * @return immutable value
     */
    public static ProfileOffer of(String id, List<EffectiveProfile.Capability> capabilities, List<GuaranteeRef> guarantees) {
        return new ProfileOffer(id, capabilities, guarantees);
    }

    /**
     * Returns the identifier of the offered profile.
     *
     * @return exact id value
     */
    public String id() {
        return id;
    }

    /**
     * Returns the optional capabilities declared by the offer.
     *
     * @return exact ordered capability declaration
     */
    public List<EffectiveProfile.Capability> capabilities() {
        return capabilities;
    }

    /**
     * Returns the ordered guarantee references declared by the offer.
     *
     * @return exact guarantees value
     */
    public List<GuaranteeRef> guarantees() {
        return guarantees;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ProfileOffer that && id.equals(that.id) && capabilities.equals(that.capabilities)
                && guarantees.equals(that.guarantees);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, capabilities, guarantees);
    }

    @Override
    public String toString() {
        return "ProfileOffer[redacted]";
    }

    private static List<GuaranteeRef> copyGuarantees(List<GuaranteeRef> guarantees) {
        Objects.requireNonNull(guarantees, "guarantees");
        List<GuaranteeRef> snapshot = new ArrayList<>();
        for (GuaranteeRef guarantee : guarantees) {
            if (snapshot.size() >= 64) {
                throw new IllegalArgumentException("Profile offer has too many guarantees");
            }
            snapshot.add(Objects.requireNonNull(guarantee, "guarantee"));
        }
        return List.copyOf(snapshot);
    }
}
