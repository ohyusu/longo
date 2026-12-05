package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.material.PreparedCall;
import io.github.ohyusu.longo.durable.material.PreparedOperation;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.ReadToolBinding;
import io.github.ohyusu.longo.durable.material.ReadResourceContract;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Current target disclosure check, independent of executor recovery permission.
 *
 * <p>The observation owner validates the retained original PreparedCall and its complete Turn/source
 * association before calling. Every new or cached effect page and public effect material read must
 * call again; a previous true result is not a grant to disclose later. This port returns no target
 * material and grants no execution or Session access.</p>
 * @hidden
 */
public interface EffectDisclosure {
    /**
     * Policy with a fixed view identity that grants no effect or read-source disclosure.
     */
    EffectDisclosure DENY = new EffectDisclosure() {
        private final String view = "sha256:"
                + EvidenceDigests.sha256("cfa.effect-disclosure-deny/1"
                    .getBytes(StandardCharsets.UTF_8));

        public boolean permits(TrustedOwner viewer, TurnRef exactTurn, PreparedCall verifiedOriginal) {
            return false;
        }

        public String viewRef(TrustedOwner viewer) {
            return view;
        }
    };

    /**
     * Current permission-view identity, independent of the adopted Effect data prefix. The authority
     * captures it before a read and checks it again before returning any cached or newly formed view.
     * Unavailable target state must fail closed rather than return an older identity or the DENY view.
     *
     * @param viewer authenticated subject whose current disclosure view is inspected
     * @return identity of the current permission view, stable only while its relevant grants remain unchanged
     */
    String viewRef(TrustedOwner viewer);

    /**
     * Tests the authenticated viewer's current target permission for this already verified original.
     * Implementations must not substitute the executor, submitter or approver for the actual viewer.
     *
     * @param viewer authenticated subject requesting disclosure
     * @param exactTurn Turn whose original effect association was verified by the observation owner
     * @param verifiedOriginal original PreparedCall whose source and target associations were verified
     * @return whether this viewer may currently inspect that original target effect
     */
    boolean permits(TrustedOwner viewer, TurnRef exactTurn, PreparedCall verifiedOriginal);

    /**
     * Rechecks the actual viewer for a closed original operation. Existing PG policies retain
     * their exact behavior; Workspace disclosure requires an explicit Host implementation.
     * A structural target or a historical approval is not a current permission grant.
     */
    default boolean permitsOperation(TrustedOwner viewer, TurnRef exactTurn, PreparedOperation verifiedOriginal) {
        Objects.requireNonNull(viewer);
        Objects.requireNonNull(exactTurn);
        Objects.requireNonNull(verifiedOriginal);
        if (!exactTurn.equals(verifiedOriginal.source().turnRef())) return false;
        return verifiedOriginal instanceof PreparedCall pg && permits(viewer, exactTurn, pg);
    }

    /**
     * Resolves only a verified original read source. Empty means no disclosure grant.
     *
     * @param source original read input whose Turn, publication and Tool association have been verified
     * @return a declaration of the exact source association, or empty when no declaration is available
     */
    default Optional<ReadDisclosureBinding> bindRead(ReadDisclosureSource source) {
        return Optional.empty();
    }

    /**
     * Rechecks the actual viewer's current permission; a retained source is not a capability.
     *
     * @param viewer authenticated subject requesting disclosure
     * @param original verified original read declaration, independent of any prior permission result
     * @return whether the viewer currently has permission to inspect this exact read source
     */
    default boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
        return false;
    }

    /**
     * Explicit trusted declaration that these exact published resources are fully authorized by
     * current Session-owner READ. This does not grant access to separately protected target data.
     *
     * @param release exact immutable publication declaring the read Tool and resource
     * @param toolBindingId published read Tool binding
     * @param resourceSlot resource slot used by that Tool
     * @param resourceContractRef digest of the published read resource contract
     * @param credentialSlot credential slot shared by the Tool and resource
     */
    record OwnerReadGrant(ReleaseManifest release, String toolBindingId, String resourceSlot,
            String resourceContractRef, String credentialSlot) {
        /**
         * Checks that every declared slot and contract belongs to the exact published read resource.
         *
         * @param release exact immutable publication
         * @param toolBindingId read Tool binding declared by the publication
         * @param resourceSlot resource slot used by that Tool
         * @param resourceContractRef digest of the declared read resource contract
         * @param credentialSlot credential slot shared by the Tool and resource
         * @throws IllegalArgumentException if the declaration differs from the publication
         */
        public OwnerReadGrant {
            Objects.requireNonNull(release, "release");
            toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
            resourceSlot = WireScalars.opaqueRef(resourceSlot, "resourceSlot");
            resourceContractRef = WireScalars.digest(resourceContractRef, "resourceContractRef");
            credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
            if (!(release.toolBindings().get(toolBindingId) instanceof ReadToolBinding tool)
                    || !tool.resourceSlot().equals(resourceSlot) || !tool.credentialSlot().equals(credentialSlot)
                    || !(release.resourceContracts().get(resourceSlot) instanceof ReadResourceContract resource)
                    || !resource.credentialSlot().equals(credentialSlot)
                    || !resource.contract().content().digest().equals(resourceContractRef)
                    || !release.credentialSlots().containsKey(credentialSlot)) {
                throw new IllegalArgumentException("Owner read grant differs from its exact published resource");
            }
        }

        /**
         * @return canonical content digest of the exact publication
         */
        public String releaseRef() { return release.digest(); }

        private Map<String, String> fields() {
            return Map.of("releaseRef", releaseRef(), "toolBindingId", toolBindingId,
                    "resourceSlot", resourceSlot, "resourceContractRef", resourceContractRef,
                    "credentialSlot", credentialSlot);
        }

        private boolean samePublication(ReleaseManifest candidate, String verifiedPublication,
                Supplier<String> originalDigest) {
            // This closed record graph has deterministic canonical fields. Equality proves the same
            // publication without re-encoding it; the digest fallback keeps prior compatibility.
            return release == candidate || release.equals(candidate) || verifiedPublication.equals(originalDigest.get());
        }

        private boolean matches(ReadDisclosureBinding binding, String verifiedPublication) {
            return binding.kind() == ReadDisclosureBinding.Kind.SESSION_OWNER
                    && samePublication(binding.release(), verifiedPublication, binding::releaseRef) && toolBindingId.equals(binding.toolBindingId())
                    && resourceSlot.equals(binding.resourceSlot())
                    && resourceContractRef.equals(binding.resourceContractRef())
                    && credentialSlot.equals(binding.credentialSlot());
        }
    }

    /**
     * Creates a fixed publication policy for explicitly declared Session-owner reads.
     * Current owner READ permission is still checked on every disclosure; target write effects remain denied.
     *
     * @param grants nonempty set of at most 256 exact publication declarations, copied on construction
     * @return policy binding only the declared read sources and checking the actual viewer's current READ authority
     * @throws IllegalArgumentException if the grant set is empty or exceeds its bound
     */
    static EffectDisclosure ownerAuthorizedReads(Set<OwnerReadGrant> grants) {
        Set<OwnerReadGrant> exact = Set.copyOf(grants);
        if (exact.isEmpty() || exact.size() > 256) {
            throw new IllegalArgumentException("A bounded nonempty explicit owner read grant set is required");
        }
        Map<OwnerReadGrant, String> publicationRefs = new HashMap<>();
        Map<String, List<OwnerReadGrant>> byPublication = new HashMap<>();
        for (OwnerReadGrant grant : exact) {
            String ref = grant.releaseRef();
            publicationRefs.put(grant, ref);
            byPublication.computeIfAbsent(ref, ignored -> new ArrayList<>()).add(grant);
        }
        List<Map.Entry<OwnerReadGrant, String>> verifiedGrants = publicationRefs.entrySet().stream()
                .map(entry -> Map.entry(entry.getKey(), entry.getValue())).toList();
        byPublication.replaceAll((ref, values) -> List.copyOf(values));
        Map<String, List<OwnerReadGrant>> immutablePublications = Map.copyOf(byPublication);
        List<Map<String, String>> entries = exact.stream()
                .sorted(Comparator.comparing(OwnerReadGrant::releaseRef).thenComparing(OwnerReadGrant::toolBindingId))
                .map(OwnerReadGrant::fields).toList();
        String view = InternalMaterialCodec.encode(Map.of("schema", "cfa.owner-read-disclosure/1", "grants", entries),
                1024 * 1024).digest();
        return new EffectDisclosure() {
            public String viewRef(TrustedOwner viewer) {
                Objects.requireNonNull(viewer).require(TrustedOwner.Action.READ);
                return view;
            }

            public boolean permits(TrustedOwner viewer, TurnRef turn, PreparedCall original) { return false; }

            public Optional<ReadDisclosureBinding> bindRead(ReadDisclosureSource source) {
                Objects.requireNonNull(source);
                if (source.actualBinding().tool().tool().effectKind() != EffectKind.READ_ONLY
                        || !source.sourceCall().toolName().equals(source.actualBinding().toolName())) {
                    return Optional.empty();
                }
                return immutablePublications.getOrDefault(source.releaseRef(), List.of()).stream()
                        .filter(grant -> grant.toolBindingId().equals(source.actualBinding().toolName()))
                        .findFirst().map(grant -> new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER,
                                source.turnRef(), grant.release(), grant.toolBindingId(), grant.resourceSlot(),
                                grant.resourceContractRef(), grant.credentialSlot(), Optional.empty(),
                                Optional.empty(), Optional.empty()));
            }

            public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
                return Objects.requireNonNull(viewer).currentAuthority().test(TrustedOwner.Action.READ)
                        && verifiedGrants.stream().anyMatch(grant -> grant.getKey().matches(Objects.requireNonNull(original),
                                grant.getValue()));
            }
        };
    }

}
