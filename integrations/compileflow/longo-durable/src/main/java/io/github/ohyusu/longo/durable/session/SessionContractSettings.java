package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Optional;
import io.github.ohyusu.longo.durable.material.MaterialProtection;

/**
 * Trusted deployment policy. A syntactically valid qualification digest grants no qualification.
 * @hidden
 */
public record SessionContractSettings(EffectiveProfile profile, String defaultReleaseRef, String storageNamespaceRef,
        int maxParentsPerOwner, int maxSessionsPerOwner, int maxCreatesPerParent, SessionReleaseCatalog releases,
        ControlAuthorization controls, InteractionAuthorization interactions,
        InteractionMaterialResolver interactionMaterials, Optional<MaterialProtection> materialProtection,
        EffectDisclosure effectDisclosure, SessionBindingResolver sessionBindings) {
    /**
     * Existing profiles do not gain binding authority implicitly.
     *
     * @param profile PostgreSQL execution and retention profile selected by the trusted deployment
     * @param defaultReleaseRef exact default publication content reference
     * @param storageNamespaceRef bounded storage namespace shared by retained Session materials
     * @param maxParentsPerOwner maximum parent scopes per owner, from 1 through 16
     * @param maxSessionsPerOwner maximum Sessions per owner, from 1 through 1,024
     * @param maxCreatesPerParent maximum accepted creates per parent, from 1 through the owner Session limit
     * @param releases local publication-to-deployment resolver for exact retained releases
     * @param controls current local permission checks for accepted-control delivery and recovery
     * @param interactions current local actor permission checks for exact interactions
     * @param interactionMaterials trusted resolver of original interaction material and published implementations
     * @param materialProtection configured authenticated material protection, or empty where the profile permits raw storage
     * @param effectDisclosure current viewer permission policy for original effect and read-source disclosure
     */
    public SessionContractSettings(EffectiveProfile profile, String defaultReleaseRef, String storageNamespaceRef,
            int maxParentsPerOwner, int maxSessionsPerOwner, int maxCreatesPerParent, SessionReleaseCatalog releases,
            ControlAuthorization controls, InteractionAuthorization interactions,
            InteractionMaterialResolver interactionMaterials, Optional<MaterialProtection> materialProtection,
            EffectDisclosure effectDisclosure) {
        this(profile, defaultReleaseRef, storageNamespaceRef, maxParentsPerOwner, maxSessionsPerOwner,
                maxCreatesPerParent, releases, controls, interactions, interactionMaterials, materialProtection,
                effectDisclosure, SessionBindingResolver.UNAVAILABLE);
    }

    /**
     * Explicit source-owner read policy; all other optional authority remains denied.
     *
     * @param profile PostgreSQL execution and retention profile selected by the trusted deployment
     * @param defaultReleaseRef exact default publication content reference
     * @param storageNamespaceRef bounded storage namespace shared by retained Session materials
     * @param maxParentsPerOwner maximum parent scopes per owner, from 1 through 16
     * @param maxSessionsPerOwner maximum Sessions per owner, from 1 through 1,024
     * @param maxCreatesPerParent maximum accepted creates per parent, from 1 through the owner Session limit
     * @param releases local publication-to-deployment resolver for exact retained releases
     * @param controls current local permission checks for accepted-control delivery and recovery
     * @param effectDisclosure current viewer permission policy for original effect and read-source disclosure
     */
    public SessionContractSettings(EffectiveProfile profile, String defaultReleaseRef, String storageNamespaceRef,
            int maxParentsPerOwner, int maxSessionsPerOwner, int maxCreatesPerParent, SessionReleaseCatalog releases,
            ControlAuthorization controls, EffectDisclosure effectDisclosure) {
        this(profile, defaultReleaseRef, storageNamespaceRef, maxParentsPerOwner, maxSessionsPerOwner,
                maxCreatesPerParent, releases, controls, InteractionAuthorization.DENY,
                InteractionMaterialResolver.UNAVAILABLE, Optional.empty(), effectDisclosure);
    }

    /**
     * Constructs a profile with control authorization and no optional interaction, disclosure or binding authority.
     *
     * @param profile PostgreSQL execution and retention profile selected by the trusted deployment
     * @param defaultReleaseRef exact default publication content reference
     * @param storageNamespaceRef bounded storage namespace shared by retained Session materials
     * @param maxParentsPerOwner maximum parent scopes per owner, from 1 through 16
     * @param maxSessionsPerOwner maximum Sessions per owner, from 1 through 1,024
     * @param maxCreatesPerParent maximum accepted creates per parent, from 1 through the owner Session limit
     * @param releases local publication-to-deployment resolver for exact retained releases
     * @param controls current local permission checks for accepted-control delivery and recovery
     */
    public SessionContractSettings(EffectiveProfile profile, String defaultReleaseRef, String storageNamespaceRef,
            int maxParentsPerOwner, int maxSessionsPerOwner, int maxCreatesPerParent, SessionReleaseCatalog releases,
            ControlAuthorization controls) {
        this(profile, defaultReleaseRef, storageNamespaceRef, maxParentsPerOwner, maxSessionsPerOwner,
                maxCreatesPerParent, releases, controls, InteractionAuthorization.DENY,
                InteractionMaterialResolver.UNAVAILABLE, Optional.empty());
    }

    /**
     * Adds explicit interaction resolvers without authenticated material protection or effect disclosure.
     * Profiles requiring protected interaction material cannot use this construction.
     *
     * @param profile PostgreSQL execution and retention profile selected by the trusted deployment
     * @param defaultReleaseRef exact default publication content reference
     * @param storageNamespaceRef bounded storage namespace shared by retained Session materials
     * @param maxParentsPerOwner maximum parent scopes per owner, from 1 through 16
     * @param maxSessionsPerOwner maximum Sessions per owner, from 1 through 1,024
     * @param maxCreatesPerParent maximum accepted creates per parent, from 1 through the owner Session limit
     * @param releases local publication-to-deployment resolver for exact retained releases
     * @param controls current local permission checks for accepted-control delivery and recovery
     * @param interactions current local actor permission checks for exact interactions
     * @param interactionMaterials trusted resolver of original interaction material and published implementations
     */
    public SessionContractSettings(EffectiveProfile profile, String defaultReleaseRef, String storageNamespaceRef,
            int maxParentsPerOwner, int maxSessionsPerOwner, int maxCreatesPerParent, SessionReleaseCatalog releases,
            ControlAuthorization controls, InteractionAuthorization interactions,
            InteractionMaterialResolver interactionMaterials) {
        this(profile, defaultReleaseRef, storageNamespaceRef, maxParentsPerOwner, maxSessionsPerOwner,
                maxCreatesPerParent, releases, controls, interactions, interactionMaterials, Optional.empty());
    }

    /**
     * Retains existing construction behavior: no target effect disclosure is granted implicitly.
     *
     * @param profile PostgreSQL execution and retention profile selected by the trusted deployment
     * @param defaultReleaseRef exact default publication content reference
     * @param storageNamespaceRef bounded storage namespace shared by retained Session materials
     * @param maxParentsPerOwner maximum parent scopes per owner, from 1 through 16
     * @param maxSessionsPerOwner maximum Sessions per owner, from 1 through 1,024
     * @param maxCreatesPerParent maximum accepted creates per parent, from 1 through the owner Session limit
     * @param releases local publication-to-deployment resolver for exact retained releases
     * @param controls current local permission checks for accepted-control delivery and recovery
     * @param interactions current local actor permission checks for exact interactions
     * @param interactionMaterials trusted resolver of original interaction material and published implementations
     * @param materialProtection configured authenticated material protection, or empty where the profile permits raw storage
     */
    public SessionContractSettings(EffectiveProfile profile, String defaultReleaseRef, String storageNamespaceRef,
            int maxParentsPerOwner, int maxSessionsPerOwner, int maxCreatesPerParent, SessionReleaseCatalog releases,
            ControlAuthorization controls, InteractionAuthorization interactions,
            InteractionMaterialResolver interactionMaterials, Optional<MaterialProtection> materialProtection) {
        this(profile, defaultReleaseRef, storageNamespaceRef, maxParentsPerOwner, maxSessionsPerOwner,
                maxCreatesPerParent, releases, controls, interactions, interactionMaterials, materialProtection,
                EffectDisclosure.DENY);
    }

    /**
     * Validates the PostgreSQL profile, namespace protection and retained owner-capacity limits.
     * Callbacks remain trusted current-authority ports; syntax alone does not establish deployment qualification.
     *
     * @param profile PostgreSQL execution and retention profile selected by the trusted deployment
     * @param defaultReleaseRef exact default publication content reference
     * @param storageNamespaceRef bounded storage namespace shared by retained Session materials
     * @param maxParentsPerOwner maximum parent scopes per owner, from 1 through 16
     * @param maxSessionsPerOwner maximum Sessions per owner, from 1 through 1,024
     * @param maxCreatesPerParent maximum accepted creates per parent, from 1 through the owner Session limit
     * @param releases local publication-to-deployment resolver for exact retained releases
     * @param controls current local permission checks for accepted-control delivery and recovery
     * @param interactions current local actor permission checks for exact interactions
     * @param interactionMaterials trusted resolver of original interaction material and published implementations
     * @param materialProtection configured authenticated material protection, or empty where the profile permits raw storage
     * @param effectDisclosure current viewer permission policy for original effect and read-source disclosure
     * @param sessionBindings trusted preparation of exact CREATE binding material
     * @throws IllegalArgumentException if the profile, protection identity or capacity limits are incompatible
     * @throws NullPointerException if a required profile, resolver, policy or protection container is null
     */
    public SessionContractSettings {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(materialProtection, "materialProtection");
        Objects.requireNonNull(releases, "releases");
        Objects.requireNonNull(controls, "controls");
        Objects.requireNonNull(interactions, "interactions");
        Objects.requireNonNull(interactionMaterials, "interactionMaterials");
        Objects.requireNonNull(effectDisclosure, "effectDisclosure");
        Objects.requireNonNull(sessionBindings, "sessionBindings");
        if (!(profile.value().execution() instanceof EffectiveProfile.PgExecution)
                || !(profile.value().retention() instanceof EffectiveProfile.PgRetention)) {
            throw new IllegalArgumentException("A PostgreSQL profile is required");
        }
        defaultReleaseRef = WireScalars.digest(defaultReleaseRef, "defaultReleaseRef");
        storageNamespaceRef = WireScalars.opaqueRef(storageNamespaceRef, "storageNamespaceRef");
        if (profile.value().execution().actions().contains(EffectiveProfile.Action.RESPOND)
                && materialProtection.isEmpty()) {
            throw new IllegalArgumentException("Strong Interaction profile requires authenticated material storage");
        }
        if (materialProtection.isPresent()
                && !storageNamespaceRef.equals(materialProtection.orElseThrow().identity().storageNamespaceRef())) {
            throw new IllegalArgumentException("Material protection storage namespace differs");
        }
        if (storageNamespaceRef.length() > 160 || maxParentsPerOwner < 1 || maxParentsPerOwner > 16
                || maxSessionsPerOwner < 1 || maxSessionsPerOwner > 1024 || maxCreatesPerParent < 1
                || maxCreatesPerParent > maxSessionsPerOwner) {
            throw new IllegalArgumentException("Invalid owner capacity");
        }
    }

    @Override
    public String toString() {
        return "SessionContractSettings[redacted]";
    }
}
