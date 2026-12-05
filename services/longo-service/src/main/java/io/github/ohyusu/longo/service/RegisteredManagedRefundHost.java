package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.ReadDisclosureSource;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.io.InputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;

/**
 * Exact immutable release registrations over actual handles and independently qualified current runtimes.
 * Factories and selectors are trusted deployment code, never request-supplied extensions. Resources are borrowed.
 * A registration identifies configuration; it neither grants execution authority nor proves arbitrary adapter honesty.
 * @hidden
 */
public final class RegisteredManagedRefundHost implements ManagedRefundHost {
    private static final String RAW = "opaque-bytes/v1";

    public record ModelRegistration(String bindingId, ResolvedModelBinding resolution,
            Function<ResolvedModelBinding, DurableModelBinding> factory) {
        public ModelRegistration {
            bindingId = WireScalars.opaqueRef(bindingId, "bindingId");
            Objects.requireNonNull(resolution);
            Objects.requireNonNull(factory);
            if (!bindingId.equals(resolution.modelSlot())) {
                throw invalid();
            }
        }

        @Override
        public String toString() {
            return "ModelRegistration[redacted]";
        }
    }

    @FunctionalInterface
    public interface ReadSelector {
        Optional<TargetResource> select(ReadDisclosureSource original, ResourceBinding frozen);
    }

    public record ReadRegistration(String bindingId, String resourceBindingId,
            Function<ResourceBinding, DurableToolBinding> factory, ReadSelector selector) {
        public ReadRegistration {
            bindingId = WireScalars.opaqueRef(bindingId, "bindingId");
            resourceBindingId = WireScalars.opaqueRef(resourceBindingId, "resourceBindingId");
            Objects.requireNonNull(factory);
            Objects.requireNonNull(selector);
        }

        @Override
        public String toString() {
            return "ReadRegistration[redacted]";
        }
    }

    public record Configuration(ScopeContext source, SecurityAuthority security, ActorRef executor,
            FileRetainedContent content, MeasuredRuntime measured, RuntimeQualificationReader qualifications,
            String compatibilityRef, SchemaContent defaults, Map<String, ResourceBinding> resources,
            List<ModelRegistration> models, List<ReadRegistration> reads, List<ToolLink> refunds) {
        public Configuration {
            Objects.requireNonNull(source);
            Objects.requireNonNull(security);
            Objects.requireNonNull(executor);
            Objects.requireNonNull(content);
            Objects.requireNonNull(measured);
            Objects.requireNonNull(qualifications);
            compatibilityRef = WireScalars.digest(compatibilityRef, "compatibilityRef");
            Objects.requireNonNull(defaults);
            resources = Map.copyOf(resources);
            models = List.copyOf(models);
            reads = List.copyOf(reads);
            refunds = List.copyOf(refunds);
            if (executor.kind() != ActorRef.Kind.SERVICE || models.isEmpty() || models.size() > 16
                    || resources.isEmpty() || resources.size() > 16 || refunds.isEmpty()
                    || reads.size() + refunds.size() > 16) {
                throw invalid();
            }
            resources
                .keySet()
                .forEach(key -> WireScalars.opaqueRef(key, "resourceBindingId"));
            if (refunds
                .stream()
                .anyMatch(link -> link.refundTarget().isEmpty())) {
                throw invalid();
            }
        }

        @Override
        public String toString() {
            return "ManagedHostConfiguration[redacted]";
        }
    }

    /**
     * Complete R exists before any deployment identity is computed.
     */
    public record Registration(ReleaseManifest release, Map<String, byte[]> retainedContent, Configuration configuration,
            Function<Bindings, DurableAgentDeployment> deploymentFactory) {
        public Registration {
            Objects.requireNonNull(release);
            Objects.requireNonNull(configuration);
            Objects.requireNonNull(deploymentFactory);
            retainedContent = copyContent(retainedContent);
        }

        @Override
        public Map<String, byte[]> retainedContent() {
            return copyContent(retainedContent);
        }

        @Override
        public String toString() {
            return "ManagedReleaseRegistration[redacted]";
        }
    }

    /**
     * Exact objects supplied once to a trusted factory; its draft must not be published, bound or started.
     */
    public record Bindings(PostgresManagedRefundRuntime runtime, ReleaseManifest release,
            Map<String, DurableModelBinding> models, Map<String, DurableToolBinding> reads) {
        public Bindings {
            Objects.requireNonNull(runtime);
            Objects.requireNonNull(release);
            models = Map.copyOf(models);
            reads = Map.copyOf(reads);
        }

        @Override
        public String toString() {
            return "ManagedHostBindings[redacted]";
        }
    }

    public record Assembly(RegisteredManagedRefundHost host, PostgresManagedRefundRuntime runtime,
            ManagedReleaseCatalog catalog, Map<String, PublishedRelease> publications) {
        public Assembly {
            Objects.requireNonNull(host);
            Objects.requireNonNull(runtime);
            Objects.requireNonNull(catalog);
            publications = Map.copyOf(publications);
            if (publications.isEmpty()) {
                throw invalid();
            }
        }

        /**
         * Convenience for an explicitly single-release assembly; never chooses a default from multiple entries.
         */
        public PublishedRelease publication() {
            if (publications.size() != 1) {
                throw new IllegalStateException("An exact Release is required");
            }
            return publications.values().iterator().next();
        }

        @Override
        public String toString() {
            return "RegisteredManagedAssembly[redacted]";
        }
    }

    private final Configuration domain;
    private final PostgresRefundAuthority target;
    private volatile Map<String, Ready> ready;

    private record Ready(Configuration config, PublishedRelease publication, ReleaseManifest release,
            ExecutionRegistration registration, Map<String, DurableModelBinding> actualModels,
            Map<String, DurableToolBinding> actualReads, List<ModelLink> models, List<ToolLink> tools,
            RuntimeAttestation startup, RuntimeCompatibility compatibility) {}

    private RegisteredManagedRefundHost(Configuration domain, PostgresRefundAuthority target) {
        this.domain = Objects.requireNonNull(domain);
        this.target = Objects.requireNonNull(target);
    }

    public static Assembly create(Configuration config, PostgresRefundAuthority target, ReleaseManifest release,
            Map<String, byte[]> retainedContent, Function<Bindings, DurableAgentDeployment> deploymentFactory) {
        return create(target, List.of(new Registration(release, retainedContent, config, deploymentFactory)));
    }

    /**
     * One domain/runtime; every actual factory runs once before the immutable catalog becomes visible.
     */
    public static Assembly create(PostgresRefundAuthority target, List<Registration> registrations) {
        List<Registration> exact = List.copyOf(registrations);
        if (exact.isEmpty() || exact.size() > 1024) {
            throw invalid();
        }
        Configuration domain = exact.get(0).configuration();
        Set<String> ids = new HashSet<>();
        for (Registration registration : exact) {
            if (!ids.add(registration.release().digest())) {
                throw invalid();
            }
            Configuration config = registration.configuration();
            if (!domain.source().equals(config.source()) || !domain.security().equals(config.security())
                    || !domain.executor().equals(config.executor()) || domain.content() != config.content()) {
                throw invalid();
            }
        }
        RegisteredManagedRefundHost host = new RegisteredManagedRefundHost(domain, target);
        PostgresManagedRefundRuntime runtime = new PostgresManagedRefundRuntime(host, target);
        Map<String, Ready> states = new LinkedHashMap<>();
        Map<String, PublishedRelease> publications = new LinkedHashMap<>();
        for (Registration registration : exact) {
            Ready state = host.prepare(registration, runtime);
            states.put(state.release().digest(), state);
            publications.put(state.release().digest(), state.publication());
        }
        ManagedReleaseCatalog catalog = ManagedReleaseCatalog.of(List.copyOf(publications.values()));
        host.ready = Map.copyOf(states);
        return new Assembly(host, runtime, catalog, publications);
    }

    private Ready prepare(Registration input, PostgresManagedRefundRuntime runtime) {
        Configuration config = input.configuration();
        ReleaseManifest release = input.release();
        MaterialJoins.release(release);
        Map<String, DurableModelBinding> actualModels = new LinkedHashMap<>();
        List<ModelLink> models = new ArrayList<>();
        for (ModelRegistration registration : config.models()) {
            DurableModelBinding actual = Objects.requireNonNull(registration
                .factory()
                .apply(registration.resolution()));
            if (actualModels.putIfAbsent(registration.bindingId(), actual) != null) {
                throw invalid();
            }
            models.add(
                    new ModelLink(actual.model().provider(), actual.model().modelId(), actual.implementationDigest(),
                            registration.bindingId()));
        }
        Map<String, DurableToolBinding> actualReads = new LinkedHashMap<>();
        List<ToolLink> tools = new ArrayList<>(config.refunds());
        for (ReadRegistration registration : config.reads()) {
            ResourceBinding resource = require(config.resources().get(registration.resourceBindingId()));
            DurableToolBinding actual = Objects.requireNonNull(registration.factory().apply(resource));
            if (!actual.toolName().equals(registration.bindingId())
                    || actualReads.putIfAbsent(registration.bindingId(), actual) != null) {
                throw invalid();
            }
            tools.add(
                    new ToolLink(actual.toolName(), actual.tool().provider(), actual.implementationDigest(),
                            registration.bindingId()));
        }
        if (tools.stream().map(ToolLink::releaseToolBindingId).distinct().count() != tools.size()
                || tools.stream().map(ToolLink::toolName).distinct().count() != tools.size()) {
            throw invalid();
        }
        DurableAgentDeployment draft = Objects.requireNonNull(input
            .deploymentFactory()
            .apply(new Bindings(runtime, release, actualModels, actualReads)));
        if (draft.executionRegistration().isPresent()) {
            throw invalid();
        }
        if (draft.models().size() != actualModels.size() || draft.tools().size() != tools.size()
                || !release.modelBindings().keySet().equals(actualModels.keySet())) {
            throw invalid();
        }
        Map<String, ExecutionRegistration.ModelRoute> modelRoutes = new LinkedHashMap<>();
        for (var entry : actualModels.entrySet()) {
            var actual = entry.getValue();
            if (draft
                .models()
                .stream()
                .noneMatch(value -> value == actual)) {
                throw invalid();
            }
            ModelBinding declared = require(release.modelBindings().get(entry.getKey()));
            if (!declared.modelId().equals(actual.model().modelId())) {
                throw invalid();
            }
            modelRoutes.put(entry.getKey(),
                    new ExecutionRegistration.ModelRoute(actual.model().provider(), actual.model().modelId(),
                            "sha256:" + actual.implementationDigest()));
        }
        Map<String, ExecutionRegistration.ToolRoute> toolRoutes = new LinkedHashMap<>();
        for (ReadRegistration registration : config.reads()) {
            DurableToolBinding actual = actualReads.get(registration.bindingId());
            if (draft.tools().stream().noneMatch(value -> value == actual) || actual.executor() == runtime
                    || actual.reconciler().orElse(null) == runtime
                    || !(release.toolBindings().get(registration.bindingId()) instanceof ReadToolBinding declaration)
                    || !require(config.resources().get(registration.resourceBindingId()))
                .resourceSlot()
                .equals(declaration.resourceSlot())) {
                throw invalid();
            }
            toolRoutes.put(registration.bindingId(),
                    new ExecutionRegistration.ReadRoute(actual.toolName(), actual.tool().provider(),
                            "sha256:" + actual.implementationDigest(), registration.resourceBindingId()));
        }
        for (ToolLink link : config.refunds()) {
            var actual = draft
                .tools()
                .stream()
                .filter(value -> value.toolName().equals(link.toolName()))
                .findFirst()
                .orElseThrow(RegisteredManagedRefundHost::invalid);
            runtime.validateBinding(actual);
            if (!actual.tool().provider().equals(link.provider())
                    || !actual.implementationDigest().equals(link.runtimeImplementationDigest())) {
                throw invalid();
            }
            if (!(release.toolBindings().get(link.releaseToolBindingId()) instanceof PgWriteToolBinding write)) {
                throw invalid();
            }
            RefundTarget refund = link.refundTarget().orElseThrow();
            ResourceBinding resource = require(config.resources().get(refund.resourceBindingId()));
            if (!resource.resourceSlot().equals(write.resourceSlot())
                    || !resource.equals(target.resourceBinding(resource.resourceSlot(), resource.resolverContractRef()))) {
                throw invalid();
            }
            toolRoutes.put(link.releaseToolBindingId(),
                    new ExecutionRegistration.PgRefundRoute(actual.toolName(), actual.tool().provider(),
                            "sha256:" + actual.implementationDigest(), refund.resourceBindingId(),
                            refund.operationNamespace()));
        }
        SessionBindingResolver.Prepared.validateBindings(release, config.resources(), resolutions(config),
                config.defaults());
        ExecutionRegistration registration = new ExecutionRegistration(release.digest(), config.resources(),
                resolutions(config), config.defaults(), modelRoutes, toolRoutes);
        registration.validateRelease(release);
        DurableAgentDeployment deployment = draft.withExecutionRegistration(registration);
        PublishedRelease publication = PublishedRelease.of(release.bytes(), input.retainedContent(), deployment);
        RuntimeDescriptor descriptor = config.measured().descriptor();
        var qualification =
                config
            .qualifications()
            .requireActive(release.digest(), descriptor.digest(), config.compatibilityRef());
        RuntimeAttestation startup = new RuntimeAttestation(release.digest(), descriptor.digest(),
                qualification.compatibility().digest(), "worker-" + UUID.randomUUID(), now());
        MaterialJoins.runtime(startup, qualification.compatibility(), descriptor, release);
        CodecDescriptor environmentCodec = require(release.codecs().get(descriptor.environment().codecId()));
        if (environmentCodec.encoding() != CodecDescriptor.Encoding.EXACT_BYTES
                || !environmentCodec.schemaId().equals(descriptor.environment().schemaId())
                || environmentCodec.schemaRevision() != descriptor.environment().schemaRevision()) {
            throw invalid();
        }
        publication.retainedContent().forEach((ref, bytes) -> {
            if (!ref.equals(domain.content().put(bytes))) {
                throw invalid();
            }
            domain.content().retainReleaseArtifact(ref, bytes.length, release.digest());
        });
        domain.content().put(release.bytes());
        domain.content().put(registration.bytes());
        domain.content().retainReleaseArtifact(registration.digest(), registration.bytes().length, release.digest());
        domain.content().put(descriptor.bytes());
        if (!domain
            .content()
            .put(config.measured().environmentBytes())
            .equals(descriptor.environment().content().digest())) {
            throw invalid();
        }
        domain.content().put(qualification.compatibility().bytes());
        qualification.evidence().forEach((ref, bytes) -> {
            if (!ref.equals(domain.content().put(bytes))) {
                throw invalid();
            }
        });
        domain.content().put(startup.bytes());
        pinDistribution(descriptor.distributionDigest(), release.digest());
        return new Ready(config, publication, release, registration, Map.copyOf(actualModels), Map.copyOf(actualReads),
                List.copyOf(models), List.copyOf(tools), startup, qualification.compatibility());
    }

    private void pinDistribution(String digest, String releaseRef) {
        try (InputStream in = domain.content().openArtifact(digest)) {
            byte[] buffer = new byte[65536];
            long length = 0;
            for (int n; (n = in.read(buffer)) != -1; ) {
                length = Math.addExact(length, n);
            }
            domain.content().retainReleaseArtifact(digest, length, releaseRef);
        } catch (IOException failure) {
            throw new IllegalStateException("Runtime distribution unavailable");
        }
    }

    private static Map<String, ResolvedModelBinding> resolutions(Configuration config) {
        Map<String, ResolvedModelBinding> result = new LinkedHashMap<>();
        config.models().forEach(value -> {
            if (result.putIfAbsent(value.bindingId(), value.resolution()) != null) {
                throw invalid();
            }
        });
        return Map.copyOf(result);
    }

    @Override
    public ScopeContext sourceScope() {
        return domain.source();
    }

    @Override
    public SecurityAuthority securityAuthority() {
        return domain.security();
    }

    @Override
    public ActorRef executor() {
        return domain.executor();
    }

    @Override
    public Set<String> releaseRefs() {
        return states().keySet();
    }

    @Override
    public List<ToolLink> tools(String releaseRef) {
        return exact(releaseRef).tools();
    }

    @Override
    public List<ModelLink> models(String releaseRef) {
        return exact(releaseRef).models();
    }

    @Override
    public ReleaseManifest publication(String releaseRef) {
        return exact(releaseRef).release();
    }

    @Override
    public void requireCurrentPublication(String releaseRef) {
        currentQualification(exact(releaseRef));
    }

    @Override
    public SessionBindingResolver.Prepared prepareSession(TrustedOwner owner, ReleaseManifest release,
            String definitionDigest, EffectiveProfile profile) {
        Ready state = exact(release.digest());
        owner.require(TrustedOwner.Action.CREATE_SESSION);
        if (!state.publication().binding().value().equals(definitionDigest)) {
            throw invalid();
        }
        currentQualification(state);
        Configuration config = state.config();
        List<SessionBindingResolver.Block> blocks = new ArrayList<>();
        Map<String, byte[]> raw = new TreeMap<>();
        for (Blob blob : SessionBindingResolver.Prepared.requiredBlobs(state.release())) {
            raw.put(blob.digest(), content(blob.digest(), RAW));
        }
        raw.put(config.defaults().content().digest(), content(config.defaults().content().digest(), RAW));
        config
            .resources()
            .values()
            .forEach(value -> raw.put(value.resolverContractRef(), content(value.resolverContractRef(), RAW)));
        resolutions(config)
            .values()
            .forEach(value -> raw.put(value.resolverContractRef(), content(value.resolverContractRef(), RAW)));
        raw
            .values()
            .forEach(bytes -> blocks.add(new SessionBindingResolver.Block(RAW, bytes)));
        return SessionBindingResolver.Prepared.closed(state.release(), state.registration(), definitionDigest, profile,
                config.resources(), resolutions(config), config.defaults(), blocks);
    }

    @Override
    public void verifySessionBinding(SessionBinding frozen, ExecutionRegistration originalRegistration) {
        Ready state = exact(frozen.releaseRef());
        originalRegistration.validateSessionBinding(frozen);
        if (!originalRegistration.digest().equals(state.registration().digest())) {
            throw invalid();
        }
        currentQualification(state);
    }

    @Override
    public RuntimeEvidence materializationRuntime(ReleaseManifest release, DurableStepEvidence actualStep,
            EffectInvocation actual) {
        Ready state = exact(release.digest());
        actualInvocation(actual, state);
        var registered = state.publication().deployment().runtime();
        if (Objects.requireNonNull(actualStep).runtimeGeneration() != registered.generation()
                || !actualStep.runtimeCapabilityDigest().equals(registered.capabilityDigest())) {
            throw invalid();
        }
        currentQualification(state);
        return new RuntimeEvidence(state.startup(), state.compatibility(), state.config().measured().descriptor());
    }

    @Override
    public DispatchInputs dispatch(PreparedCall original, EffectInvocation actual) {
        Ready state = exact(original.source().releaseRef());
        actualInvocation(actual, state);
        currentQualification(state);
        var observation = target.observeCredential();
        if (observation.status() != PostgresRefundAuthority.Status.CONFIRMED) {
            throw new IllegalStateException("Target credential authentication was not observed");
        }
        return new DispatchInputs(observation.value().orElseThrow(), state.startup(), state.compatibility(),
                state.config().measured().descriptor());
    }

    @Override
    public Optional<TargetResource> readTarget(ReadDisclosureSource original, ResourceBinding frozen) {
        Ready state = exact(original.releaseRef());
        ExecutionRegistration registration =
                original.executionRegistration().orElseThrow(RegisteredManagedRefundHost::invalid);
        if (!registration.digest().equals(state.registration().digest())) {
            throw invalid();
        }
        for (ReadRegistration read : state.config().reads()) {
            DurableToolBinding actual = state.actualReads().get(read.bindingId());
            if (original.sourceCall().toolName().equals(actual.toolName())) {
                if (!frozen.equals(state.config().resources().get(read.resourceBindingId()))) {
                    throw invalid();
                }
                return Objects.requireNonNull(read.selector().select(original, frozen));
            }
        }
        return Optional.empty();
    }

    private void currentQualification(Ready state) {
        Configuration config = state.config();
        var current = config
            .qualifications()
            .requireActive(state.release().digest(), config.measured().descriptor().digest(),
                    state.compatibility().digest());
        if (!current.compatibility().equals(state.compatibility())) {
            throw invalid();
        }
    }

    private static void actualInvocation(EffectInvocation actual, Ready state) {
        if (!"DISPATCH".equals(actual.operation())
                || EffectInvocation.current().orElseThrow(RegisteredManagedRefundHost::invalid) != actual
                || state.startup().observedAt().isAfter(actual.observedBeginInvocationAcceptedAt())) {
            throw invalid();
        }
    }

    private Ready exact(String releaseRef) {
        WireScalars.digest(releaseRef, "releaseRef");
        Ready result = states().get(releaseRef);
        if (result == null) {
            throw new IllegalStateException("Exact Managed Release is unavailable");
        }
        return result;
    }

    private Map<String, Ready> states() {
        Map<String, Ready> result = ready;
        if (result == null) {
            throw new IllegalStateException("Managed Host assembly is not complete");
        }
        return result;
    }

    @Override
    public byte[] content(String digest, String schema) {
        return domain.content().content(digest, schema);
    }

    @Override
    public InputStream openArtifact(String digest) {
        return domain.content().openArtifact(digest);
    }

    @Override
    public void retainArtifact(String digest, long length, TurnRef owner) {
        domain.content().retainArtifact(digest, length, owner);
    }

    private static Map<String, byte[]> copyContent(Map<String, byte[]> original) {
        if (Objects.requireNonNull(original).size() > 4096) {
            throw invalid();
        }
        Map<String, byte[]> copy = new LinkedHashMap<>();
        long total = 0;
        for (var entry : original.entrySet()) {
            byte[] bytes = Objects.requireNonNull(entry.getValue());
            total = Math.addExact(total, bytes.length);
            if (total > 1_073_741_824L) {
                throw invalid();
            }
            copy.put(WireScalars.digest(entry.getKey(), "contentRef"), bytes.clone());
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static <T> T require(T value) {
        if (value == null) {
            throw invalid();
        }
        return value;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid registered Managed Host binding");
    }

    @Override
    public String toString() {
        return "RegisteredManagedRefundHost[redacted]";
    }
}
