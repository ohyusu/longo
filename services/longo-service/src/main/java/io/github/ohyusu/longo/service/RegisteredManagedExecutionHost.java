package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.durable.postgres.PostgresContextRetrievalBindings;
import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.skill.SkillLoader;
import io.github.ohyusu.longo.skill.SkillReviewCodec;
import java.io.IOException;
import java.util.HashSet;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.MeasuredRuntime;
import io.github.ohyusu.longo.durable.postgres.RuntimeQualificationReader;
import io.github.ohyusu.longo.durable.runtime.ReleaseExecutionSubject;
import io.github.ohyusu.longo.service.application.SkillPublicationInputs;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Arrays;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.ExecutionRegistration;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.SessionBinding;
import io.github.ohyusu.longo.durable.postgres.ManagedExecutionHost;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRuntime;
import io.github.ohyusu.longo.durable.session.MemoryAuthorization;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Trusted composition of exact published READ and business WRITE deployments. This observes the supplied
 * Java handles and original registration; business writes additionally require independent active runtime
 * qualification and the Host's explicit target authority.
 * Models/tools and their resources remain borrowed from the application. Not a public plugin SPI. @hidden
 */
public final class RegisteredManagedExecutionHost implements io.github.ohyusu.longo.durable.postgres.ManagedBusinessHost {
    private static final String RAW = "opaque-bytes/v1";
    private final Map<String, Ready> exact;
    private final Qualification qualification;
    private final Optional<ManagedExecutionHost.ReadAccess> onlineReads;
    private final BusinessAuthority business;
    private final Map<String, RuntimeAttestation> startup;

    /** Trusted existing resource and retained-content authorities. They grant no runtime qualification. */
    public record BusinessAuthority(SecurityAuthority security, ActorRef executor,
            io.github.ohyusu.longo.durable.postgres.RetainedContent content,
            io.github.ohyusu.longo.durable.session.EffectDisclosure readDisclosure) {
        public BusinessAuthority {
            Objects.requireNonNull(security); Objects.requireNonNull(executor); Objects.requireNonNull(content);
            Objects.requireNonNull(readDisclosure);
            if (executor.kind() != ActorRef.Kind.SERVICE) throw invalid();
        }
    }

    private record Qualification(String domainRef, ScopeContext scope, MeasuredRuntime measured,
            RuntimeQualificationReader reader, Map<String,RuntimeCompatibility> originals,
            Map<String,String> deploymentEvidence, Map<String,ReleaseExecutionSubject> subjects,
            Map<String,SkillPublicationInputs> skills, byte[] deploymentBytes) {}

    private record Ready(PublishedRelease publication, ReleaseManifest release, ExecutionRegistration registration,
            Map<String, byte[]> closure) {}

    public record Assembly(RegisteredManagedExecutionHost host, PostgresManagedRuntime runtime,
            ManagedReleaseCatalog catalog, Map<String, PublishedRelease> publications) {
        public Assembly {
            Objects.requireNonNull(host);
            Objects.requireNonNull(runtime);
            Objects.requireNonNull(catalog);
            publications = Map.copyOf(publications);
        }
    }

    private RegisteredManagedExecutionHost(Map<String, Ready> exact, Qualification qualification,
            ManagedExecutionHost.ReadAccess onlineReads, BusinessAuthority business) {
        this.business = business;
        this.qualification = qualification;
        this.exact = Map.copyOf(exact);
        this.onlineReads = Optional.ofNullable(onlineReads);
        if (this.exact.keySet().stream().anyMatch(this::requiresOnlineReadAccess) && this.onlineReads.isEmpty())
            throw new IllegalArgumentException("Declared online READ resources require their current access adapter");
        Map<String, RuntimeAttestation> observed = new TreeMap<>();
        if (business != null) {
            if (qualification == null) throw invalid();
            for (Ready value : this.exact.values()) {
                String release = value.release().digest();
                value.closure().forEach((ref, bytes) -> {
                    if (!ref.equals(business.content().put(bytes))) throw invalid();
                    business.content().retainReleaseArtifact(ref, bytes.length, release);
                });
                byte[] registrationBytes = value.registration().bytes();
                if (!value.registration().digest().equals(business.content().put(registrationBytes))) throw invalid();
                business.content().retainReleaseArtifact(value.registration().digest(), registrationBytes.length, release);
                for (Material material : List.of(value.release(), qualification.measured().descriptor(),
                        qualification.originals().get(release))) {
                    if (!material.digest().equals(business.content().put(material.bytes()))) throw invalid();
                    business.content().retainReleaseArtifact(material.digest(), material.bytes().length, release);
                }
                byte[] environment = qualification.measured().environmentBytes();
                String environmentRef = qualification.measured().descriptor().environment().content().digest();
                if (!business.content().put(environment).equals(environmentRef)) throw invalid();
                business.content().retainReleaseArtifact(environmentRef, environment.length, release);
                var approved = qualification.reader().requireActive(release, qualification.measured().descriptor().digest(),
                        qualification.originals().get(release).digest());
                approved.evidence().forEach((ref, bytes) -> {
                    if (!ref.equals(business.content().put(bytes))) throw invalid();
                    business.content().retainReleaseArtifact(ref, bytes.length, release);
                });
                String distribution = qualification.measured().descriptor().distributionDigest();
                try (var in = business.content().openArtifact(distribution)) {
                    byte[] block = new byte[65536]; long length = 0;
                    for (int count; (count = in.read(block)) != -1;) length = Math.addExact(length, count);
                    business.content().retainReleaseArtifact(distribution, length, release);
                } catch (IOException failure) { throw new IllegalStateException("Original runtime distribution unavailable", failure); }
                var attestation = new RuntimeAttestation(release, qualification.measured().descriptor().digest(),
                        qualification.originals().get(release).digest(), "business-host", Instant.now().truncatedTo(ChronoUnit.MICROS));
                if (!attestation.digest().equals(business.content().put(attestation.bytes()))) throw invalid();
                business.content().retainReleaseArtifact(attestation.digest(), attestation.bytes().length, release);
                observed.put(release, attestation);
            }
        }
        startup = Map.copyOf(observed);
    }

    @Override public Optional<ManagedExecutionHost.ReadAccess> readAccess() { return onlineReads; }

    /** Binds current online READ access before the original runtime is assembled. */
    public static Assembly createWithOnlineReads(List<PublishedRelease> publications, ManagedExecutionHost.ReadAccess reads) {
        return create(publications, null, null, null, null, null, null, null, Objects.requireNonNull(reads));
    }

    /** Composes online READ access with the existing explicit Memory authority. */
    public static Assembly createWithOnlineReads(List<PublishedRelease> publications, ManagedExecutionHost.ReadAccess reads,
            MemoryAuthorization memory) {
        return create(publications, null, null, null, null, Objects.requireNonNull(memory), null, null,
                Objects.requireNonNull(reads));
    }

    /** Composes online READ access with exact original Child targets. */
    public static Assembly createWithOnlineReads(List<PublishedRelease> publications, ManagedExecutionHost.ReadAccess reads,
            List<io.github.ohyusu.longo.durable.postgres.PostgresChildTargetRegistration> targets,
            io.github.ohyusu.longo.durable.postgres.PostgresSessionChildren.ChildAuthorization authorization) {
        return create(publications, null, null, null, null, null, List.copyOf(targets),
                Objects.requireNonNull(authorization), Objects.requireNonNull(reads));
    }

    /**
     * Freezes already constructed actual deployments; no user-controlled code or network is loaded.
     * Every supplied publication must contain an exact execution registration derived by its trusted factory.
     */
    public static Assembly create(List<PublishedRelease> publications) {
        if(publications.stream().anyMatch(p -> ReleaseManifest.read(p.manifest()).policies().skillMaterials().isPresent())) throw invalid();
        return create(publications,null,null);
    }

    /**
     * Explicitly binds borrowed Retrieval sources before the original Host is constructed.
     * The resulting runtime still requires a matching Context-capable profile and registered graph;
     * source bindings do not grant runtime qualification or source access.
     */
    public static Assembly create(List<PublishedRelease> publications,
            PostgresContextRetrievalBindings retrievalBindings) {
        Objects.requireNonNull(retrievalBindings, "retrievalBindings");
        if (publications.stream().anyMatch(p -> ReleaseManifest.read(p.manifest()).policies().skillMaterials().isPresent()))
            throw invalid();
        return create(publications, null, retrievalBindings);
    }

    private static Assembly create(List<PublishedRelease> publications, Qualification qualification,
            PostgresContextRetrievalBindings retrievalBindings) {
        return create(publications, qualification, retrievalBindings, null, null);
    }

    /** Registers the complete original Summary execution closure before any Session is admitted. @hidden */
    public static Assembly create(List<PublishedRelease> publications,
            PostgresContextRetrievalBindings retrievalBindings,
            PostgresModelAttemptStore models,
            PostgresManagedRuntime.SummarySettings summaries) {
        Objects.requireNonNull(retrievalBindings, "retrievalBindings");
        Objects.requireNonNull(models, "models");
        Objects.requireNonNull(summaries, "summaries");
        if (publications.stream().anyMatch(p -> ReleaseManifest.read(p.manifest()).policies().skillMaterials().isPresent()))
            throw invalid();
        return create(publications, null, retrievalBindings, models, summaries);
    }

    /**
     * Binds current shared Memory authorization without selecting the Context graph or Summary accounting.
     * A matching Memory profile is separately required before admission; no qualification is granted.
     */
    public static Assembly createWithMemory(List<PublishedRelease> publications, MemoryAuthorization memory) {
        return createWithMemory(publications, null, null, null, memory);
    }

    /** Binds both explicit Retrieval and Memory; neither binding grants current source access. */
    public static Assembly createWithMemory(List<PublishedRelease> publications,
            PostgresContextRetrievalBindings retrieval, MemoryAuthorization memory) {
        return createWithMemory(publications, Objects.requireNonNull(retrieval, "retrieval"), null, null, memory);
    }

    /** Binds the complete declared Context/Summary/Memory runtime before original admission. */
    public static Assembly createWithMemory(List<PublishedRelease> publications,
            PostgresContextRetrievalBindings retrieval, PostgresModelAttemptStore models,
            PostgresManagedRuntime.SummarySettings summaries, MemoryAuthorization memory) {
        Objects.requireNonNull(memory, "memory");
        if ((models == null) != (summaries == null) || models != null && retrieval == null) throw invalid();
        if (publications.stream().anyMatch(p -> ReleaseManifest.read(p.manifest()).policies().skillMaterials().isPresent())) throw invalid();
        return create(publications, null, retrieval, models, summaries, memory);
    }

    private static Assembly create(List<PublishedRelease> publications, Qualification qualification,
            PostgresContextRetrievalBindings retrievalBindings,
            PostgresModelAttemptStore models,
            PostgresManagedRuntime.SummarySettings summaries) {
        return create(publications, qualification, retrievalBindings, models, summaries, null);
    }

    private static Assembly create(List<PublishedRelease> publications, Qualification qualification,
            PostgresContextRetrievalBindings retrievalBindings, PostgresModelAttemptStore models,
            PostgresManagedRuntime.SummarySettings summaries, MemoryAuthorization memory) {
        return create(publications, qualification, retrievalBindings, models, summaries, memory, null, null);
    }

    /** Registers first-party Child collection and explicit same-application targets before any admission. @hidden */
    public static Assembly createWithChildren(List<PublishedRelease> publications,
            List<io.github.ohyusu.longo.durable.postgres.PostgresChildTargetRegistration> targets,
            io.github.ohyusu.longo.durable.postgres.PostgresSessionChildren.ChildAuthorization authorization) {
        Objects.requireNonNull(targets, "targets"); Objects.requireNonNull(authorization, "authorization");
        if (publications.stream().anyMatch(p -> ReleaseManifest.read(p.manifest()).policies().skillMaterials().isPresent()))
            throw invalid();
        return create(publications, null, null, null, null, null, List.copyOf(targets), authorization);
    }

    private static Assembly create(List<PublishedRelease> publications, Qualification qualification,
            PostgresContextRetrievalBindings retrievalBindings, PostgresModelAttemptStore models,
            PostgresManagedRuntime.SummarySettings summaries, MemoryAuthorization memory,
            List<io.github.ohyusu.longo.durable.postgres.PostgresChildTargetRegistration> childTargets,
            io.github.ohyusu.longo.durable.postgres.PostgresSessionChildren.ChildAuthorization childAuthorization) {
        return create(publications, qualification, retrievalBindings, models, summaries, memory, childTargets,
                childAuthorization, null);
    }

    private static Assembly create(List<PublishedRelease> publications, Qualification qualification,
            PostgresContextRetrievalBindings retrievalBindings, PostgresModelAttemptStore models,
            PostgresManagedRuntime.SummarySettings summaries, MemoryAuthorization memory,
            List<io.github.ohyusu.longo.durable.postgres.PostgresChildTargetRegistration> childTargets,
            io.github.ohyusu.longo.durable.postgres.PostgresSessionChildren.ChildAuthorization childAuthorization,
            ManagedExecutionHost.ReadAccess onlineReads) {
        return create(publications, qualification, retrievalBindings, models, summaries, memory,
                childTargets, childAuthorization, onlineReads, null);
    }

    private static Assembly create(List<PublishedRelease> publications, Qualification qualification,
            PostgresContextRetrievalBindings retrievalBindings, PostgresModelAttemptStore models,
            PostgresManagedRuntime.SummarySettings summaries, MemoryAuthorization memory,
            List<io.github.ohyusu.longo.durable.postgres.PostgresChildTargetRegistration> childTargets,
            io.github.ohyusu.longo.durable.postgres.PostgresSessionChildren.ChildAuthorization childAuthorization,
            ManagedExecutionHost.ReadAccess onlineReads, BusinessAuthority business) {
        List<PublishedRelease> supplied = List.copyOf(Objects.requireNonNull(publications));
        if (supplied.isEmpty() || supplied.size() > 1024) {
            throw invalid();
        }
        Map<String, Ready> ready = new LinkedHashMap<>();
        Map<String, PublishedRelease> byRef = new LinkedHashMap<>();
        Map<io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest,
                io.github.ohyusu.longo.durable.binding.DurableToolBinding> collect = new LinkedHashMap<>();
        for (PublishedRelease publication : supplied) {
            ReleaseManifest release = ReleaseManifest.read(publication.manifest(), publication.releaseRef());
            var deployment = publication.deployment();
            if (deployment.question().isPresent()
                    || deployment
                        .tools()
                        .stream()
                        .anyMatch(tool -> tool.tool().tool().effectKind() != EffectKind.READ_ONLY && business == null)) {
                throw invalid();
            }
            ExecutionRegistration registration =
                    deployment.executionRegistration().orElseThrow(RegisteredManagedExecutionHost::invalid);
            registration.validateRelease(release);
            registration.validateDeployment(deployment);
            for (var tool : deployment.tools()) {
                if (!io.github.ohyusu.longo.durable.child.DurableChildCollectBinding.reserved(tool.toolName())) continue;
                if (childTargets == null || !io.github.ohyusu.longo.durable.child.DurableChildCollectBinding.isCollect(tool)
                        || !release.runtimeContract().processDefinition().content().digest().equals("sha256:"
                            + io.github.ohyusu.longo.durable.DurableAgentService.bundledManagedProcessDefinitionDigest()))
                    throw invalid();
                var identity = new io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest(
                        io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity.create(deployment).digest());
                if (collect.putIfAbsent(identity, tool) != null) throw invalid();
            }
            if (ready.putIfAbsent(release.digest(),
                    new Ready(publication, release, registration, publication.retainedContent())) != null) {
                throw invalid();
            }
            byRef.put(release.digest(), publication);
        }
        if (childTargets != null && (childTargets.isEmpty() || childTargets.size() > 64 || collect.isEmpty())) throw invalid();
        RegisteredManagedExecutionHost host = new RegisteredManagedExecutionHost(ready,qualification,onlineReads,business);
        PostgresManagedRuntime runtime = business != null
                ? new io.github.ohyusu.longo.durable.postgres.PostgresManagedBusinessRuntime(host)
                : childTargets != null
                ? new PostgresManagedRuntime(host, retrievalBindings, models, summaries, memory,
                    new PostgresManagedRuntime.ChildSettings(childTargets, childAuthorization, collect))
                : memory != null
                ? new PostgresManagedRuntime(host, retrievalBindings, models, summaries, memory)
                : models != null ? new PostgresManagedRuntime(host, retrievalBindings, models, summaries) : retrievalBindings == null
                ? new PostgresManagedRuntime(host) : new PostgresManagedRuntime(host, retrievalBindings);
        if (runtime instanceof io.github.ohyusu.longo.durable.postgres.PostgresManagedBusinessRuntime writes)
            writes.register(supplied.stream().map(PublishedRelease::deployment).toList());
        if (models != null) supplied.forEach(publication -> runtime.validateDeployment(publication.deployment()));
        return new Assembly(host, runtime, ManagedReleaseCatalog.of(supplied), byRef);
    }

    /** Supported trusted deployment declarations. Neither enum value proves that a deployment is clean. */
    public enum DeploymentMode { CLEAN_DEPLOYMENT, CONTROLLED_STOPPED_CUTOVER }

    /**
     * Builds exact evidence for review by the existing trusted runtime qualification authority.
     * It does not attest its truth or grant execution. A stopped cutover requires the original owner-exit evidence.
     * @param publications exact complete registered deployments
     * @param domainRef execution protocol domain, not Session command scope
     * @param scope original material protection domain
     * @param mode deployment condition asserted by trusted deployment operators
     * @param ownerExitEvidenceRef mandatory only for stopped cutover
     * @return canonical evidence that must be approved and retained by the qualification authority
     */
    public static CanonicalMaterial deploymentEvidence(List<PublishedRelease> publications,String domainRef,ScopeContext scope,
            DeploymentMode mode,Optional<String> ownerExitEvidenceRef) {
        String runtime = null;
        for (var publication : publications) {
            var review = ReleaseManifest.read(publication.manifest()).policies().skillMaterials().orElseThrow(RegisteredManagedExecutionHost::invalid).review().content();
            byte[] bytes = publication.retainedMaterial(review.digest()); MaterialJoins.verifyBlob(review, bytes);
            String selected = SkillReviewCodec.readReview(bytes).subject().runtimeDescriptorRef();
            if (runtime != null && !runtime.equals(selected)) throw invalid(); runtime = selected;
        }
        return deploymentEvidence(publications, domainRef, scope, WireScalars.digest(runtime, "runtimeDescriptorRef"), mode, ownerExitEvidenceRef);
    }

    /** Exact deployment evidence for independent qualification, including applications without Skills. */
    public static CanonicalMaterial deploymentEvidence(List<PublishedRelease> publications, String domainRef, ScopeContext scope,
            RuntimeDescriptor measured, DeploymentMode mode, Optional<String> ownerExitEvidenceRef) {
        return deploymentEvidence(publications, domainRef, scope, Objects.requireNonNull(measured).digest(), mode, ownerExitEvidenceRef);
    }

    private static CanonicalMaterial deploymentEvidence(List<PublishedRelease> publications, String domainRef, ScopeContext scope,
            String runtimeRef, DeploymentMode mode, Optional<String> ownerExitEvidenceRef) {
        var actual = List.copyOf(publications); Objects.requireNonNull(scope); Objects.requireNonNull(mode); Objects.requireNonNull(ownerExitEvidenceRef);
        domainRef = WireScalars.opaqueRef(domainRef, "domainRef");
        if ((mode == DeploymentMode.CONTROLLED_STOPPED_CUTOVER) != ownerExitEvidenceRef.isPresent() || actual.isEmpty() || actual.size() > 1024) throw invalid();
        Map<String,Object> fields = new TreeMap<>(); fields.put("schema", "cfa.execution-eligibility-deployment/1"); fields.put("domainRef", domainRef);
        fields.put("scopeContext", Map.of("authorityId", scope.authorityId(), "tenantId", scope.tenantId(), "applicationId", scope.applicationId()));
        Map<String,String> requirements = new TreeMap<>();
        for (var publication : actual) {
            var release = ReleaseManifest.read(publication.manifest());
            if (requirements.putIfAbsent(publication.releaseRef(), ExecutionRequirement.create(release, publication.deployment()).digest()) != null) throw invalid();
        }
        fields.put("releaseRequirements", requirements); fields.put("runtimeDescriptorRef", WireScalars.digest(runtimeRef, "runtimeDescriptorRef"));
        fields.put("mode", mode.name());
        ownerExitEvidenceRef.ifPresent(ref -> fields.put("ownerExitEvidenceRef", WireScalars.digest(ref, "ownerExitEvidenceRef")));
        return InternalMaterialCodec.encode(fields, 262_144);
    }
    /**
     * Opens reviewed-Skill execution only from actual runtime measurement and an ACTIVE trusted qualification.
     * The qualification authority, not a caller-provided map or package, establishes the truth of review and
     * clean/stopped-cutover evidence. Mixed or unknown old-worker topology is unsupported. Resources remain borrowed.
     * @param publications exact actual reviewed READ deployments
     * @param domainRef actual execution protocol domain
     * @param scope actual material protection domain
     * @param measured actual running Java/platform measurement
     * @param reader existing trusted qualification reader; rechecked for each new admission
     * @param compatibilityRefs exact Release to original qualification digest
     * @param deploymentEvidenceRefs exact Release to original approved deployment evidence digest
     * @return qualified assembly; does not mutate qualification or management state
     */
    public static Assembly createReviewed(List<PublishedRelease> publications,String domainRef,ScopeContext scope,
            MeasuredRuntime measured,RuntimeQualificationReader reader,Map<String,String> compatibilityRefs,
            Map<String,String> deploymentEvidenceRefs) {
        return createReviewed(publications, domainRef, scope, measured, reader, compatibilityRefs, deploymentEvidenceRefs, null);
    }

    /**
     * Composes exact online READ bindings with the existing ACTIVE reviewed-runtime qualification.
     * The same original deployment/artifact checks remain mandatory; the adapter grants no qualification.
     * The Host must also install its matching EffectDisclosure on the original Session settings.
     */
    public static Assembly createReviewedWithOnlineReads(List<PublishedRelease> publications,
            ManagedExecutionHost.ReadAccess reads, String domainRef, ScopeContext scope,
            MeasuredRuntime measured, RuntimeQualificationReader reader, Map<String,String> compatibilityRefs,
            Map<String,String> deploymentEvidenceRefs) {
        return createReviewed(publications, domainRef, scope, measured, reader, compatibilityRefs,
                deploymentEvidenceRefs, Objects.requireNonNull(reads));
    }

    private static Assembly createReviewed(List<PublishedRelease> publications,String domainRef,ScopeContext scope,
            MeasuredRuntime measured,RuntimeQualificationReader reader,Map<String,String> compatibilityRefs,
            Map<String,String> deploymentEvidenceRefs, ManagedExecutionHost.ReadAccess reads) {
        return create(publications, qualify(publications, domainRef, scope, measured, reader, compatibilityRefs,
                deploymentEvidenceRefs, true), null, null, null, null, null, null, reads);
    }

    /** Same registered domain, with original business adapters and independently ACTIVE runtime qualification. */
    public static Assembly createBusiness(List<PublishedRelease> publications, String domainRef, ScopeContext scope,
            MeasuredRuntime measured, RuntimeQualificationReader reader, Map<String,String> compatibilityRefs,
            Map<String,String> deploymentEvidenceRefs, BusinessAuthority authority, ManagedExecutionHost.ReadAccess reads) {
        return create(publications, qualify(publications, domainRef, scope, measured, reader, compatibilityRefs,
                deploymentEvidenceRefs, false), null, null, null, null, null, null, reads, Objects.requireNonNull(authority));
    }

    private static Qualification qualify(List<PublishedRelease> publications,String domainRef,ScopeContext scope,
            MeasuredRuntime measured,RuntimeQualificationReader reader,Map<String,String> compatibilityRefs,
            Map<String,String> deploymentEvidenceRefs, boolean requireSkills) {
        List<PublishedRelease> supplied=List.copyOf(publications);
        domainRef=WireScalars.opaqueRef(domainRef,"domainRef"); Objects.requireNonNull(scope);Objects.requireNonNull(measured);Objects.requireNonNull(reader);
        compatibilityRefs=Map.copyOf(compatibilityRefs);deploymentEvidenceRefs=Map.copyOf(deploymentEvidenceRefs);
        Set<String> refs=supplied.stream().map(PublishedRelease::releaseRef).collect(Collectors.toUnmodifiableSet());
        if(supplied.isEmpty() || supplied.size()!=refs.size() || !compatibilityRefs.keySet().equals(refs)
                || !deploymentEvidenceRefs.keySet().equals(refs)) throw invalid();
        if(Set.copyOf(deploymentEvidenceRefs.values()).size()!=1) throw invalid();
        Map<String,RuntimeCompatibility> qualified=new TreeMap<>();Map<String,ReleaseExecutionSubject> subjects=new TreeMap<>();
        Map<String,SkillPublicationInputs> retainedSkills=new TreeMap<>();byte[] deploymentBytes=null;
        for(PublishedRelease publication:supplied) {
            ReleaseManifest release=ReleaseManifest.read(publication.manifest());
            SkillPublicationInputs skills = release.policies().skillMaterials().isPresent()
                    ? SkillPublicationInputs.read(release, publication.retainedContent()) : null;
            if (requireSkills && skills == null || skills != null && !skills.review().subject().runtimeDescriptorRef().equals(measured.descriptor().digest())) throw invalid();
            // Ordered runtime artifacts are checked against the actual process, not supplied review strings.
            try {
                var actual=OrderedRuntimeArtifacts.capture();
                actual.requireMatches(release);
                if(skills != null && !actual.artifact(SkillLoader.class).content().digest()
                        .equals(skills.review().subject().loaderArtifactRef())) throw invalid();
            }
            catch(IOException failure) { throw new IllegalStateException("Actual reviewed runtime artifacts unavailable",failure); }
            var current=reader.requireActive(release.digest(),measured.descriptor().digest(),
                    WireScalars.digest(compatibilityRefs.get(release.digest()),"compatibilityRef"));
            validateQualification(publication,supplied,domainRef,scope,measured,current,
                    WireScalars.digest(deploymentEvidenceRefs.get(release.digest()),"deploymentEvidenceRef"),skills);
            if (skills != null) retainedSkills.put(release.digest(),skills);
            byte[] shared=current.evidence().get(deploymentEvidenceRefs.get(release.digest()));
            if(deploymentBytes==null) deploymentBytes=shared.clone();
            else if(!Arrays.equals(deploymentBytes,shared)) throw invalid();
            if(!current.compatibility().digest().equals(compatibilityRefs.get(release.digest()))) throw invalid();
            qualified.put(release.digest(),current.compatibility());
            if (skills != null) {
                var subject=skills.review().subject();
                subjects.put(release.digest(),new ReleaseExecutionSubject(release.digest(),subject.snapshotRef(),
                        SkillReviewCodec.review(skills.review()).digest(),subject.reviewPolicyRef(),
                        subject.runtimeDescriptorRef(),skills.review().validFrom(),skills.review().validUntil()));
            }
        }
        return new Qualification(domainRef,scope,measured,reader,Map.copyOf(qualified),
                deploymentEvidenceRefs,Map.copyOf(subjects),Map.copyOf(retainedSkills),deploymentBytes);
    }

    @Override public boolean supportsExecutionEligibility() { return qualification!=null && !qualification.subjects().isEmpty(); }
    @Override public void requireExecutionEligibilityDomain(String domainRef, ScopeContext actualScope, String qualificationRef) {
        if(qualification==null || !qualification.domainRef().equals(domainRef) || !qualification.scope().equals(actualScope)
                || !qualification.deploymentEvidence().values().iterator().next().equals(qualificationRef)) throw invalid();
    }
    @Override public ReleaseExecutionSubject executionSubject(String releaseRef) {
        Ready state=require(releaseRef);
        if(qualification==null) throw invalid();
        // Original identity remains resolvable after review expiry or registry retirement for revocation/replay.
        return Objects.requireNonNull(qualification.subjects().get(state.release().digest()));
    }

    private static void validateQualification(PublishedRelease publication,List<PublishedRelease> publications,String domainRef,ScopeContext scope,
            MeasuredRuntime measured,RuntimeQualificationReader.QualifiedRuntime qualified,String deploymentRef,SkillPublicationInputs skills) {
        ReleaseManifest release=ReleaseManifest.read(publication.manifest());
        for(var binding:publication.deployment().executionRegistration().orElseThrow().resourceBindings().values()) {
            ResourceContract contract = release.resourceContracts().get(binding.resourceSlot());
            byte[] bytes = contract instanceof ReadResourceContract read
                    && ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA.equals(read.contract().schemaId())
                    ? publication.retainedMaterial(read.contract().content().digest())
                    : contract instanceof BusinessResourceContract business ? publication.retainedMaterial(business.contract().content().digest()) : null;
            requireResourceScope(binding, contract, bytes, scope);
            var credential = release.credentialSlots().get(binding.credentialSlot());
            if (credential == null || !credential.resolverContract().content().digest().equals(binding.resolverContractRef())
                    || !credential.audience().equals(binding.audience())) throw invalid();
        }
        RuntimeCompatibility original=qualified.compatibility();RuntimeDescriptor descriptor=measured.descriptor();
        MaterialJoins.runtime(new RuntimeAttestation(release.digest(),descriptor.digest(),original.digest(),
                "reviewed-host",Instant.now().truncatedTo(ChronoUnit.MICROS)),original,descriptor,release);
        CodecDescriptor codec=release.codecs().get(descriptor.environment().codecId());
        if(codec==null || codec.encoding()!=CodecDescriptor.Encoding.EXACT_BYTES || !codec.schemaId().equals(descriptor.environment().schemaId())
                || codec.schemaRevision()!=descriptor.environment().schemaRevision()) throw invalid();
        Map<String,byte[]> evidence=qualified.evidence();Map<String,Blob> declared=new TreeMap<>();
        for(Blob b:original.evidence()) if(declared.putIfAbsent(b.digest(),b)!=null) throw invalid();
        if(!declared.keySet().equals(evidence.keySet())) throw invalid();
        for(Blob b:declared.values()) {
            byte[] bytes=evidence.get(b.digest());
            if(bytes==null || bytes.length!=b.byteLength() || !b.digest().equals("sha256:"+EvidenceDigests.sha256(bytes))) throw invalid();
        }
        byte[] deployment=evidence.get(deploymentRef); if(deployment==null || deployment.length>262_144) throw invalid();
        Map<String,RawJsonValue> fields=StrictJsonReader.read(deployment,262_144).root().members();
        Set<String> expected=Set.of("schema","domainRef","scopeContext","releaseRequirements","runtimeDescriptorRef","mode");
        DeploymentMode mode;
        try { mode=DeploymentMode.valueOf(text(fields.get("mode"))); } catch(RuntimeException unknown) { throw invalid(); }
        Optional<String> exit=Optional.empty();
        if(mode==DeploymentMode.CONTROLLED_STOPPED_CUTOVER) {
            expected=new HashSet<>(expected);expected.add("ownerExitEvidenceRef");
            exit=Optional.of(WireScalars.digest(text(fields.get("ownerExitEvidenceRef")),"ownerExitEvidenceRef"));
            if(!evidence.containsKey(exit.orElseThrow()) || exit.orElseThrow().equals(deploymentRef)) throw invalid();
        }
        if(!fields.keySet().equals(expected) || !Arrays.equals(deployment,
                deploymentEvidence(publications,domainRef,scope,measured.descriptor(),mode,exit).bytes())) throw invalid();
        // Trusted approval must include these exact review/policy originals, not merely unrelated evidence.
        if (skills != null) for(var material:List.of(SkillReviewCodec.review(skills.review()),
                SkillReviewCodec.policy(skills.reviewPolicy()))) {
            if(!Arrays.equals(material.bytes(),evidence.get(material.digest()))) throw invalid();
        }
    }
    /** Scope is the source protection authority; online target authority comes only from its original contract. */
    static void requireResourceScope(ResourceBinding binding, ResourceContract contract, byte[] original, ScopeContext scope) {
        if (!binding.tenantId().equals(scope.tenantId()) || !binding.applicationId().equals(scope.applicationId())) throw invalid();
        final SchemaContent declared; final String credentialSlot;
        if (contract instanceof BusinessResourceContract business) {
            declared = business.contract(); credentialSlot = business.credentialSlot();
        } else if (contract instanceof ReadResourceContract read && ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA.equals(read.contract().schemaId())) {
            declared = read.contract(); credentialSlot = read.credentialSlot();
        } else {
            if (!binding.targetAuthorityId().equals(scope.authorityId())) throw invalid(); return;
        }
        MaterialJoins.verifyBlob(declared.content(), Objects.requireNonNull(original));
        var fields = StrictJsonReader.read(original, 65536).root().members();
        if (contract instanceof BusinessResourceContract business) {
            if (!fields.keySet().equals(Set.of("kind", "target", "resourceId", "description", "businessScope"))
                    || !"FIXED_BUSINESS_RECEIPT_TARGET".equals(text(fields.get("kind")))
                    || !business.businessScope().equals(text(fields.get("businessScope")))) throw invalid();
        } else if (!fields.keySet().equals(Set.of("kind", "target", "resourceId", "description", "disclosure", "adoption"))
                || !"CURRENT_BOUND_ONLINE_RESOURCE".equals(text(fields.get("kind")))
                || !"CURRENT_EXACT_TARGET_RESOURCE".equals(text(fields.get("disclosure")))
                || !"CURRENT_RESOURCE_ACCESS".equals(text(fields.get("adoption")))) throw invalid();
        if (!binding.resourceSlot().equals(text(fields.get("resourceId"))) || !binding.credentialSlot().equals(credentialSlot)) throw invalid();
        if (!(fields.get("target") instanceof RawJsonValue.ObjectValue targetValue)) throw invalid();
        var target = targetValue.members();
        if (!target.keySet().equals(Set.of("kind", "authorityId", "accountId", "namespace", "resourceId", "credential"))) throw invalid();
        WireScalars.opaqueRef(text(target.get("kind")), "kind"); WireScalars.opaqueRef(text(target.get("resourceId")), "resourceId");
        if (contract instanceof BusinessResourceContract business
                && (!business.resourceKind().equals(text(target.get("kind"))) || !business.resourceId().equals(text(target.get("resourceId"))))) throw invalid();
        if (!(target.get("credential") instanceof RawJsonValue.ObjectValue credentialValue)) throw invalid();
        var credential = credentialValue.members();
        if (!credential.keySet().equals(Set.of("authorityId", "logicalId"))) throw invalid();
        var expectedCredential = new CredentialRef(text(credential.get("authorityId")), text(credential.get("logicalId")));
        if (!binding.credentialRef().equals(expectedCredential) || !binding.targetAuthorityId().equals(text(target.get("authorityId")))
                || !binding.audience().equals(text(target.get("authorityId"))) || !binding.accountId().equals(text(target.get("accountId")))
                || !binding.namespace().equals(text(target.get("namespace")))) throw invalid();
    }

    private static String text(RawJsonValue value) {
        if(!(value instanceof RawJsonValue.StringValue s)) throw invalid();return s.value();
    }

    @Override
    public Set<String> releaseRefs() {
        return exact.keySet();
    }

    @Override
    public ReleaseManifest publication(String releaseRef) {
        return require(releaseRef).release();
    }

    @Override
    public void requireCurrentPublication(String releaseRef) {
        Ready state = require(releaseRef);
        state.registration().validateRelease(state.release());
        state.registration().validateDeployment(state.publication().deployment());
        if(qualification!=null) {
            var original=qualification.originals().get(releaseRef);
            var current=qualification.reader().requireActive(releaseRef,qualification.measured().descriptor().digest(),original.digest());
            if(!original.equals(current.compatibility())) throw invalid();
            validateQualification(state.publication(),exact.values().stream().map(Ready::publication).toList(),
                    qualification.domainRef(),qualification.scope(),qualification.measured(),current,
                    qualification.deploymentEvidence().get(releaseRef),qualification.skills().get(releaseRef));
        }
    }

    @Override
    public SessionBindingResolver.Prepared prepareSession(TrustedOwner owner, ReleaseManifest release,
            String definitionDigest, EffectiveProfile profile) {
        Objects.requireNonNull(owner).require(TrustedOwner.Action.CREATE_SESSION);
        Ready state = require(Objects.requireNonNull(release).digest());
        if (!state.publication().binding().value().equals(definitionDigest)
                || profile.value().execution().actions().contains(EffectiveProfile.Action.RESPOND) && business == null
                || ManagedProfileCapabilities.businessOperations(profile) != (business != null)) {
            throw invalid();
        }
        boolean child = ManagedProfileCapabilities.child(profile);
        String process = child || ManagedProfileCapabilities.context(profile)
                ? io.github.ohyusu.longo.durable.DurableAgentService.bundledManagedProcessDefinitionDigest()
                : io.github.ohyusu.longo.durable.DurableAgentService.bundledProcessDefinitionDigest();
        if (!release.runtimeContract().processDefinition().content().digest().equals("sha256:" + process)
                || child != state.publication().deployment().tools().stream()
                    .anyMatch(io.github.ohyusu.longo.durable.child.DurableChildCollectBinding::isCollect)) throw invalid();
        if(state.release().policies().skillMaterials().isPresent()
                && (qualification==null || !profile.value().id().equals("pg-session") || !ManagedProfileCapabilities.reviewedExecution(profile))) throw invalid();
        if(ManagedProfileCapabilities.reviewedExecution(profile) || ManagedProfileCapabilities.businessOperations(profile)) {
            if(qualification==null || !(profile.value().execution() instanceof EffectiveProfile.PgExecution execution)) throw invalid();
            requireExecutionEligibilityDomain(execution.transactionDomainRef(),qualification.scope(),execution.qualificationRef());
        }
        requireCurrentPublication(release.digest());
        ExecutionRegistration registration = state.registration();
        Map<String, byte[]> required = new TreeMap<>();
        SessionBindingResolver.Prepared
            .requiredBlobs(release)
            .forEach(blob -> put(required, state, blob.digest()));
        put(required, state, registration.resolvedDefaults().content().digest());
        registration
            .resourceBindings()
            .values()
            .forEach(value -> put(required, state, value.resolverContractRef()));
        registration
            .modelBindings()
            .values()
            .forEach(value -> put(required, state, value.resolverContractRef()));
        if(ManagedProfileCapabilities.reviewedExecution(profile) || ManagedProfileCapabilities.businessOperations(profile)) {
            String ref=((EffectiveProfile.PgExecution)profile.value().execution()).qualificationRef();
            required.put(ref,qualification.deploymentBytes().clone());
        }
        List<SessionBindingResolver.Block> blocks = new ArrayList<>();
        required
            .values()
            .forEach(bytes -> blocks.add(new SessionBindingResolver.Block(RAW, bytes)));
        return SessionBindingResolver.Prepared.closed(release, registration, definitionDigest, profile,
                registration.resourceBindings(), registration.modelBindings(), registration.resolvedDefaults(), blocks);
    }

    @Override
    public void verifySessionBinding(SessionBinding frozen, ExecutionRegistration originalRegistration) {
        Ready state = require(Objects.requireNonNull(frozen).releaseRef());
        Objects.requireNonNull(originalRegistration).validateSessionBinding(frozen);
        if (!originalRegistration.digest().equals(state.registration().digest())) {
            throw invalid();
        }
        requireCurrentPublication(frozen.releaseRef());
    }

    @Override public ScopeContext sourceScope() { requireBusiness(); return qualification.scope(); }
    @Override public SecurityAuthority securityAuthority() { return requireBusiness().security(); }
    @Override public ActorRef executor() { return requireBusiness().executor(); }
    @Override public io.github.ohyusu.longo.durable.session.EffectDisclosure readDisclosure() { return requireBusiness().readDisclosure(); }
    @Override public RuntimeEvidence materializationRuntime(ReleaseManifest release,
            io.github.ohyusu.longo.durable.protocol.DurableStepEvidence actualStep,
            com.alibaba.compileflow.durable.runtime.worker.EffectInvocation actual) {
        Ready state = require(release.digest()); var registered = state.publication().deployment().runtime();
        if (actualStep.runtimeGeneration() != registered.generation()
                || !actualStep.runtimeCapabilityDigest().equals(registered.capabilityDigest())) throw invalid();
        return businessRuntime(state, actual);
    }
    @Override public RuntimeEvidence dispatchRuntime(PreparedBusinessOperation original,
            com.alibaba.compileflow.durable.runtime.worker.EffectInvocation actual) {
        return businessRuntime(require(original.source().releaseRef()), actual);
    }
    private RuntimeEvidence businessRuntime(Ready state, com.alibaba.compileflow.durable.runtime.worker.EffectInvocation actual) {
        requireBusiness();
        if (!"DISPATCH".equals(actual.operation())
                || com.alibaba.compileflow.durable.runtime.worker.EffectInvocation.current().orElseThrow(RegisteredManagedExecutionHost::invalid) != actual
                || startup.get(state.release().digest()).observedAt().isAfter(actual.observedBeginInvocationAcceptedAt())) throw invalid();
        requireCurrentPublication(state.release().digest());
        return new RuntimeEvidence(startup.get(state.release().digest()), qualification.originals().get(state.release().digest()),
                qualification.measured().descriptor());
    }
    @Override public byte[] content(String digest, String schema) { return requireBusiness().content().content(digest, schema); }
    @Override public java.io.InputStream openArtifact(String digest) { return requireBusiness().content().openArtifact(digest); }
    @Override public void retainArtifact(String digest, long length, io.github.ohyusu.longo.api.session.TurnRef owner) {
        requireBusiness().content().retainArtifact(digest, length, owner);
    }
    private BusinessAuthority requireBusiness() { if (business == null) throw invalid(); return business; }

    private Ready require(String ref) {
        Ready result = exact.get(WireScalars.digest(ref, "releaseRef"));
        if (result == null) {
            throw invalid();
        }
        return result;
    }

    private static void put(Map<String, byte[]> required, Ready source, String ref) {
        byte[] bytes = source.closure().get(ref);
        if (bytes == null) {
            throw invalid();
        }
        required.put(ref, bytes);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Exact source-only Managed publication is unavailable or inconsistent");
    }
}
