package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import java.time.Instant;
import java.util.*;

/**
 * Trusted preparation outside CREATE locks; a prepared value contains no callback or secret.
 * @hidden
 */
@FunctionalInterface
public interface SessionBindingResolver {
    /**
     * Prepares the exact immutable material closure before the Session CREATE transaction.
     * The caller supplies an authenticated owner; preparation itself does not create a Session or grant execution.
     *
     * @param owner authenticated owner whose resources and model bindings are resolved
     * @param releaseRef exact publication selected for the new Session
     * @param definitionDigest exact runtime deployment corresponding to that publication
     * @param profile effective profile selected for creation
     * @return complete verified material input whose Session identity and database time remain unbound
     */
    Prepared prepare(TrustedOwner owner, String releaseRef, String definitionDigest, EffectiveProfile profile);

    /**
     * Resolver that refuses CREATE binding preparation with RELEASE_UNAVAILABLE.
     */
    SessionBindingResolver UNAVAILABLE =
            (owner, release, definition, profile) -> {
        throw new SessionAuthorityException(SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
    };

    /**
     * Exact bytes with their storage schema. The public accessors never expose a mutable byte array.
     *
     * @param schema storage schema of the original bytes
     * @param bytes exact retained material bytes
     */
    record Block(String schema, byte[] bytes) {
        /**
         * Validates the bounded storage schema and copies the exact material bytes.
         *
         * @param schema nonblank storage schema of at most 160 UTF-16 code units
         * @param bytes original material containing from 1 byte through 16 MiB
         * @throws IllegalArgumentException if the schema or byte length is outside its bounds
         */
        public Block {
            Objects.requireNonNull(schema);
            Objects.requireNonNull(bytes);
            if (schema.isBlank() || schema.length() > 160 || bytes.length < 1 || bytes.length > 16 * 1024 * 1024) {
                throw invalid();
            }
            bytes = bytes.clone();
        }

        /**
         * @return a defensive copy of the exact retained material bytes
         */
        @Override
        public byte[] bytes() {
            return bytes.clone();
        }

        /**
         * @return lower-case SHA-256 of the exact bytes with the sha256: prefix
         */
        public String digest() {
            return "sha256:" + EvidenceDigests.sha256(bytes);
        }

        @Override
        public String toString() {
            return "SessionBindingBlock[redacted]";
        }
    }

    /**
     * Immutable complete material input; only the Session identity and database time are deferred.
     */
    final class Prepared {
        private static final String RAW = "opaque-bytes/v1";
        private final ReleaseManifest release;
        private final ExecutionRegistration executionRegistration;
        private final ExecutionRequirement executionRequirement;
        private final String definitionDigest;
        private final EffectiveProfile profile;
        private final Map<String, ResourceBinding> resourceBindings;
        private final Map<String, ResolvedModelBinding> modelBindings;
        private final SchemaContent resolvedDefaults;
        private final List<Block> blocks;

        private Prepared(ReleaseManifest release, ExecutionRegistration executionRegistration, String definitionDigest,
                EffectiveProfile profile, Map<String, ResourceBinding> resources,
                Map<String, ResolvedModelBinding> models, SchemaContent defaults, List<Block> inputs) {
            this.release = Objects.requireNonNull(release);
            this.executionRegistration = Objects.requireNonNull(executionRegistration);
            this.definitionDigest = DurableBindingIdentities.requireDigest(definitionDigest, "definitionDigest");
            this.executionRequirement = ExecutionRequirement.create(release, executionRegistration, definitionDigest);
            this.profile = Objects.requireNonNull(profile);
            resourceBindings = Map.copyOf(resources);
            modelBindings = Map.copyOf(models);
            resolvedDefaults = Objects.requireNonNull(defaults);
            validateBindings(release, resourceBindings, modelBindings, defaults);
            executionRegistration.validateRelease(release);
            if (!resourceBindings.equals(executionRegistration.resourceBindings())
                    || !modelBindings.equals(executionRegistration.modelBindings())
                    || !defaults.equals(executionRegistration.resolvedDefaults())) {
                throw invalid();
            }
            Map<String, Block> all = new TreeMap<>();
            if (Objects.requireNonNull(inputs).size() > 2048) {
                throw invalid();
            }
            inputs.forEach(block -> add(all, Objects.requireNonNull(block)));
            add(all, new Block(release.schema(), release.bytes()));
            add(all, new Block(executionRegistration.schema(), executionRegistration.bytes()));
            add(all, new Block(executionRequirement.schema(), executionRequirement.bytes()));
            add(all, new Block("cfa.effective-profile/1", ProfileCodec.encode(profile.value()).bytes()));
            long total = 0;
            for (Block block : all.values()) {
                total = Math.addExact(total, block.bytes.length);
                if (all.size() > 2048 || total > 64L * 1024 * 1024) {
                    throw invalid();
                }
            }
            Set<String> required = new HashSet<>();
            required.add(release.digest());
            required.add(profile.digest());
            required.add(executionRegistration.digest());
            required.add(executionRequirement.digest());
            for (Blob blob : requiredBlobs(release)) {
                requireBlob(all, required, blob);
            }
            requireBlob(all, required, defaults.content());
            for (ResourceBinding resource : resourceBindings.values()) {
                requireRaw(all, required, resource.resolverContractRef());
            }
            for (ResolvedModelBinding model : modelBindings.values()) {
                requireRaw(all, required, model.resolverContractRef());
            }
            if ((ManagedProfileCapabilities.reviewedExecution(profile)
                    || ManagedProfileCapabilities.businessOperations(profile))
                    && profile.value().execution() instanceof EffectiveProfile.PgExecution execution) {
                requireRaw(all, required, execution.qualificationRef());
            }
            // Extra bytes are not silently retained under a new Session's authority.
            if (!all.keySet().equals(required)) {
                throw invalid();
            }
            blocks = List.copyOf(all.values());
        }

        /**
         * Constructs and verifies the complete material closure, rejecting missing, conflicting or extra blocks.
         *
         * @param release exact publication declaring the resources, models and codecs
         * @param executionRegistration original runtime registration matching the publication and resolved bindings
         * @param definitionDigest exact runtime deployment digest
         * @param profile effective profile to retain with the Session
         * @param resources resolved resource bindings matching the publication
         * @param models resolved model bindings matching the publication
         * @param defaults resolved defaults under the declared codec
         * @param blocks original referenced material blocks; declaration blocks are added and all content is bounded
         * @return verified immutable preparation with no Session identity or creation time yet assigned
         * @throws IllegalArgumentException if the supplied material does not form the exact bounded closure
         */
        public static Prepared closed(ReleaseManifest release, ExecutionRegistration executionRegistration,
                String definitionDigest, EffectiveProfile profile, Map<String, ResourceBinding> resources,
                Map<String, ResolvedModelBinding> models, SchemaContent defaults, List<Block> blocks) {
            return new Prepared(release, executionRegistration, definitionDigest, profile, resources, models, defaults,
                    blocks);
        }

        /**
         * @return exact immutable publication verified by this preparation
         */
        public ReleaseManifest release() {
            return release;
        }

        /**
         * @return original execution registration joined to the publication and resolved bindings
         */
        public ExecutionRegistration executionRegistration() {
            return executionRegistration;
        }

        /**
         * @return requirement derived from the exact publication, registration and deployment
         */
        public ExecutionRequirement executionRequirement() {
            return executionRequirement;
        }

        /**
         * @return exact runtime deployment digest retained for creation
         */
        public String definitionDigest() {
            return definitionDigest;
        }

        /**
         * @return effective profile retained in the verified material closure
         */
        public EffectiveProfile profile() {
            return profile;
        }

        /**
         * @return immutable resolved resource bindings keyed by their original binding identities
         */
        public Map<String, ResourceBinding> resourceBindings() {
            return resourceBindings;
        }

        /**
         * @return immutable resolved model bindings keyed by published model slots
         */
        public Map<String, ResolvedModelBinding> modelBindings() {
            return modelBindings;
        }

        /**
         * @return resolved defaults under the publication's declared codec
         */
        public SchemaContent resolvedDefaults() {
            return resolvedDefaults;
        }

        /**
         * @return immutable complete set of verified material blocks, with defensive byte access
         */
        public List<Block> blocks() {
            return blocks;
        }

        /**
         * Assigns the actual Session identity and database creation time to the prepared immutable values.
         * This constructs a value only; the authority owns persistence and CREATE acceptance.
         *
         * @param session exact Session identity selected by the CREATE authority
         * @param databaseTime original database creation instant
         * @return Session binding to the verified publication, resources, models, profile and defaults
         */
        public SessionBinding bind(SessionRef session, Instant databaseTime) {
            return new SessionBinding(session, release.digest(), resourceBindings, modelBindings, profile.digest(),
                    resolvedDefaults, databaseTime);
        }

        @Override
        public String toString() {
            return "PreparedSessionBinding[redacted]";
        }

        /**
         * Execution artifacts stay in the trusted publication store, not the Session CAS.
         *
         * @param release exact publication whose referenced material is inspected
         * @return referenced blobs required by Session material, excluding blobs used only as execution artifacts
         */
        public static List<Blob> requiredBlobs(ReleaseManifest release) {
            Set<String> artifacts = new HashSet<>();
            release
                .executionArtifacts()
                .classpath()
                .forEach(a -> artifacts.add(a.content().digest()));
            release
                .executionArtifacts()
                .platform()
                .nativeLibraries()
                .forEach(a -> artifacts.add(a.content().digest()));
            Set<String> ordinary = new HashSet<>();
            MaterialClosure
                .contents(release)
                .forEach(c -> ordinary.add(c.content().digest()));
            release
                .codecs()
                .values()
                .forEach(c -> ordinary.add(c.schemaContent().digest()));
            return MaterialClosure
                .blobs(release)
                .stream()
                .filter(blob -> !artifacts.contains(blob.digest()) || ordinary.contains(blob.digest()))
                .toList();
        }

        /**
         * Structural joins are rechecked when reading the original encrypted binding.
         *
         * @param release original publication declaring the slots and codec
         * @param resources exact resolved resource bindings to compare with those declarations
         * @param models exact resolved model bindings to compare with those declarations
         * @param defaults resolved defaults whose codec and schema must match the publication
         * @throws IllegalArgumentException if counts, slots, credentials, audience or codec associations differ
         */
        public static void validateBindings(ReleaseManifest release, Map<String, ResourceBinding> resources,
                Map<String, ResolvedModelBinding> models, SchemaContent defaults) {
            MaterialJoins.release(release);
            if (resources.size() > 16 || models.isEmpty() || models.size() > 16
                    || !models.keySet().equals(release.modelBindings().keySet())) {
                throw invalid();
            }
            Set<String> slots = new HashSet<>();
            for (var entry : resources.entrySet()) {
                WireScalars.opaqueRef(entry.getKey(), "resourceBindingId");
                ResourceBinding value = Objects.requireNonNull(entry.getValue());
                ResourceContract declared = release.resourceContracts().get(value.resourceSlot());
                String credential = declared instanceof PgResourceContract pg
                        ? pg.credentialSlot()
                        : declared instanceof ReadResourceContract read ? read.credentialSlot()
                        : declared instanceof BusinessResourceContract business ? business.credentialSlot() : null;
                if (!slots.add(value.resourceSlot()) || !Objects.equals(credential, value.credentialSlot())) {
                    throw invalid();
                }
                credential(release, value.credentialSlot(), value.resolverContractRef(), value.audience());
            }
            Set<String> credentialResources = new HashSet<>();
            release.resourceContracts().forEach((slot, contract) -> {
                if (!(contract instanceof WorkspaceResourceContract)) credentialResources.add(slot);
            });
            // Workspace slots bind their trusted execution domain through the immutable Release.
            // Their per-Session plan exists only after CREATE and is resolved from that original receipt.
            // Credential-bearing ResourceBinding values must never stand in for this relationship.
            if (!slots.equals(credentialResources)) {
                throw invalid();
            }
            for (var entry : models.entrySet()) {
                WireScalars.opaqueRef(entry.getKey(), "modelBindingId");
                ResolvedModelBinding value = Objects.requireNonNull(entry.getValue());
                ModelBinding declared = release.modelBindings().get(entry.getKey());
                if (!value.modelSlot().equals(entry.getKey())
                        || !value.credentialSlot().equals(declared.credentialSlot())) {
                    throw invalid();
                }
                credential(release, value.credentialSlot(), value.resolverContractRef(), value.audience());
            }
            CodecDescriptor codec = release.codecs().get(defaults.codecId());
            if (codec == null || !codec.schemaId().equals(defaults.schemaId())
                    || codec.schemaRevision() != defaults.schemaRevision()) {
                throw invalid();
            }
        }

        private static void credential(ReleaseManifest release, String slot, String resolver, String audience) {
            CredentialSlot declared = release.credentialSlots().get(slot);
            if (declared == null || !declared.resolverContract().content().digest().equals(resolver)
                    || !declared.audience().equals(audience)) {
                throw invalid();
            }
        }

        private static void add(Map<String, Block> all, Block block) {
            Block prior = all.putIfAbsent(block.digest(), block);
            if (prior != null && (!prior.schema.equals(block.schema) || !Arrays.equals(prior.bytes, block.bytes))) {
                throw invalid();
            }
        }

        private static void requireBlob(Map<String, Block> all, Set<String> required,
                Blob blob) {
            Block block = requireRaw(all, required, blob.digest());
            if (block.bytes.length != blob.byteLength()) {
                throw invalid();
            }
        }

        private static Block requireRaw(Map<String, Block> all, Set<String> required, String digest) {
            Block block = all.get(digest);
            if (block == null || !RAW.equals(block.schema)) {
                throw invalid();
            }
            required.add(digest);
            return block;
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid closed Session binding preparation");
    }
}
