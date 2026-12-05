package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.service.PublishedRelease;
import java.io.File;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.ManagedRefundHost;
import io.github.ohyusu.longo.durable.session.ReadDisclosureSource;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.SerializationFeature;

/**
 * Integration-test Host with explicit immutable publications and actual native runtime observation.
 * Original Session bindings and Step runtime associations are retained by the production CAS.
 * Its compatibility record alone grants no production, failover, or crash-recovery qualification.
 */
final class ManagedV2Host implements ManagedRefundHost, AutoCloseable {
    static final String DEFAULTS_SCHEMA = "cfa.test.managed-v2-session-defaults/1";
    static final String ENVIRONMENT_SCHEMA = "cfa.test.managed-v2-runtime-environment/1";
    private static final String RAW = "opaque-bytes/v1";
    private static final String MODEL = "managed-v2-test-model";
    private static final JsonMapper JSON =
            JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private final ManagedV2Publication publication;
    private final EffectiveProfile profile;
    private final ScopeContext source, target;
    private final ActorRef executor;
    private final String account;
    private final long runtimeGeneration;
    private final List<ToolLink> tools;
    private final List<ModelLink> models;
    private final RuntimeDescriptor descriptor;
    private final RuntimeCompatibility compatibility;
    private final RuntimeAttestation startup;
    private final SchemaContent defaults;
    private ExecutionRegistration executionRegistration;
    private final Path archiveDirectory, runtimeArchive;
    private final String runtimeDistribution;
    private final Map<String, Long> artifactLengths = new LinkedHashMap<>();
    private final Map<String, Stored> privateContent = new ConcurrentHashMap<>();
    private final Map<String, Set<TurnRef>> artifactOwners = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private volatile boolean compatibilityRevoked;

    ManagedV2Host(ManagedV2Publication publication, EffectiveProfile profile, ScopeContext source, ScopeContext target,
            ActorRef executor, String account, long runtimeGeneration) throws Exception {
        this(publication, profile, source, target, executor, account, runtimeGeneration, null);
    }

    ManagedV2Host(ManagedV2Publication publication, EffectiveProfile profile, ScopeContext source, ScopeContext target,
            ActorRef executor, String account, long runtimeGeneration, Path ownedTemporaryParent) throws Exception {
        this.publication = Objects.requireNonNull(publication);
        this.profile = Objects.requireNonNull(profile);
        this.source = Objects.requireNonNull(source);
        this.target = Objects.requireNonNull(target);
        this.executor = Objects.requireNonNull(executor);
        this.account = WireScalars.opaqueRef(account, "account");
        this.runtimeGeneration = WireScalars.positiveCount(runtimeGeneration, "runtimeGeneration");
        if (!profile.value().id().equals("pg-trusted-write") || !profile.value().capabilities().isEmpty()
                || Runtime.version().feature() < 21 || executor.kind() != ActorRef.Kind.SERVICE
                || !source.tenantId().equals(target.tenantId())
                || !source.applicationId().equals(target.applicationId())) {
            throw new IllegalArgumentException(
                    "Fixture requires a strong-profile runtime without optional capabilities and matching tenant/application");
        }
        ReleaseManifest release = publication.manifest();
        MaterialJoins.release(release);
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:managed-v2-fixture", "1");
        String implementation = ManagedV2Fixture.classDigest();
        tools = List.of(new ToolLink(ManagedV2Fixture.READ_TOOL, provider, implementation, ManagedV2Fixture.READ_TOOL),
                new ToolLink("refund", provider, implementation, "refund", "orders", "refund"),
                new ToolLink(ManagedV2Fixture.REVISED_REFUND_TOOL, provider, implementation,
                        ManagedV2Fixture.REVISED_REFUND_TOOL, "orders", "refund"));
        models = List.of(
                new ModelLink(ContributionIdentity.of("harness.agent-model:managed-v2-fixture", "1"), MODEL,
                        implementation, MODEL));
        defaults = publication.schemaContent("session-defaults",
                json(Map.of("modelBinding", MODEL, "resourceBinding", "orders", "toolBinding", "refund",
                        "readResourceBinding", ManagedV2Fixture.READ_RESOURCE, "readToolBinding",
                        ManagedV2Fixture.READ_TOOL, "endpointKind", "IN_PROCESS_DETERMINISTIC_FIXTURE",
                        "qualificationScope", "INTEGRATION_TEST_ONLY")), DEFAULTS_SCHEMA);
        SchemaContent environment = publication.schemaContent("runtime-environment",
                json(Map.of("javaHome", Path.of(System.getProperty("java.home")).toRealPath().toString(),
                        "javaRuntimeVersion", System.getProperty("java.runtime.version"), "javaVendor",
                        System.getProperty("java.vendor"), "osName", System.getProperty("os.name"), "osVersion",
                        System.getProperty("os.version"), "osArch", System.getProperty("os.arch"), "qualificationScope",
                        "INTEGRATION_TEST_ONLY")), ENVIRONMENT_SCHEMA);
        // A killed child cannot run close(); its crash controller must own the containing directory.
        archiveDirectory = ownedTemporaryParent == null
                ? Files.createTempDirectory("longo-managed-v2-runtime-")
                : Files.createTempDirectory(ownedTemporaryParent, "longo-managed-v2-runtime-");
        runtimeArchive = archiveDirectory.resolve("java-home.zip");
        try {
            // Captures the complete running java.home tree, rather than calling one module the distribution.
            runtimeDistribution = archiveJavaHome(Path.of(System.getProperty("java.home")), runtimeArchive);
            artifactLengths.put(runtimeDistribution, Files.size(runtimeArchive));
            release
                .executionArtifacts()
                .classpath()
                .forEach(value -> artifactLengths.put(value.content().digest(), value.content().byteLength()));
            release
                .executionArtifacts()
                .platform()
                .nativeLibraries()
                .forEach(value -> artifactLengths.put(value.content().digest(), value.content().byteLength()));
            Runtime.Version version = Runtime.version();
            descriptor = new RuntimeDescriptor(version.feature(), System.getProperty("java.vendor"), version.toString(),
                    System.getProperty("java.runtime.version"), runtimeDistribution, osFamily(), architecture(),
                    release.executionArtifacts().platform().nativeLibraries(), environment);
            Instant observed = now();
            byte[] qualificationBytes = json(Map.of("scope", "INTEGRATION_TEST_ONLY", "releaseRef", release.digest(),
                    "runtimeDescriptorRef", descriptor.digest(), "runtimeDistributionRef", runtimeDistribution, "checks",
                    List.of("actual-running-JVM-properties", "complete-java-home-artifact-retained",
                            "published-executable-closure-validated", "declared-platform-tuple-matches"),
                    "excludedClaims", List.of("production-qualification", "HA", "PITR", "SIGKILL-recovery"),
                    "observedAt", WireScalars.microInstant(observed)));
            String qualificationRef = retain(RAW, qualificationBytes);
            compatibility = new RuntimeCompatibility(release.digest(), descriptor.digest(),
                    new ActorRef("integration-test", "managed-v2-runtime-reviewer", ActorRef.Kind.SERVICE),
                    "integration-test-only-" + UUID.randomUUID(), observed,
                    List.of(new Blob(qualificationRef, qualificationBytes.length, "application/json")));
            startup = new RuntimeAttestation(release.digest(), descriptor.digest(), compatibility.digest(),
                    "integration-test-worker-" + UUID.randomUUID(), observed);
            MaterialJoins.runtime(startup, compatibility, descriptor, release);
            retain(descriptor.schema(), descriptor.bytes());
            retain(compatibility.schema(), compatibility.bytes());
            retain(startup.schema(), startup.bytes());
        } catch (Exception | Error failure) {
            try {
                deleteArchive();
            } catch (IOException | RuntimeException | Error cleanup) {
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    /**
     * Captures the real fixture draft before it is published or used by an application.
     */
    PublishedRelease register(ManagedV2Fixture fixture) {
        open();
        ReleaseManifest release = publication.manifest();
        CredentialSlot refundCredential =
                require(release.credentialSlots().get("refund-slot"), "refund credential slot");
        ModelBinding declaredModel = require(release.modelBindings().get(MODEL), "model binding");
        CredentialSlot modelCredential =
                require(release.credentialSlots().get(declaredModel.credentialSlot()), "model credential slot");
        ResourceBinding resource = new ResourceBinding("orders", target.authorityId(), target.tenantId(),
                target.applicationId(), account, "orders", "refund-slot",
                new CredentialRef("credentials", "refund-logical"),
                refundCredential.resolverContract().content().digest(), "refund-target");
        CredentialSlot readCredential =
                require(release.credentialSlots().get(ManagedV2Fixture.READ_CREDENTIAL), "order read credential slot");
        ResourceBinding readResource = new ResourceBinding(ManagedV2Fixture.READ_RESOURCE, target.authorityId(),
                target.tenantId(), target.applicationId(), account, "orders", ManagedV2Fixture.READ_CREDENTIAL,
                new CredentialRef("credentials", "order-read-logical"),
                readCredential.resolverContract().content().digest(), ManagedV2Fixture.READ_AUDIENCE);
        ResolvedModelBinding model = new ResolvedModelBinding(MODEL, "in-process:" + MODEL, "integration-test-model",
                "in-process-no-secret", declaredModel.credentialSlot(),
                new CredentialRef("credentials", "model-logical"), modelCredential
                    .resolverContract()
                    .content()
                    .digest(), modelCredential.audience());
        Map<String, ExecutionRegistration.ModelRoute> modelRoutes = new LinkedHashMap<>();
        for (ModelLink link : models) {
            var actual = fixture.deployment
                .models()
                .stream()
                .filter(v -> v.model().provider().equals(link.provider()))
                .findFirst()
                .orElseThrow();
            modelRoutes.put(link.releaseModelBindingId(),
                    new ExecutionRegistration.ModelRoute(actual.model().provider(), actual.model().modelId(),
                            "sha256:" + actual.implementationDigest()));
        }
        Map<String, ExecutionRegistration.ToolRoute> toolRoutes = new LinkedHashMap<>();
        for (ToolLink link : tools) {
            var actual = fixture.deployment
                .tools()
                .stream()
                .filter(v -> v.toolName().equals(link.toolName()))
                .findFirst()
                .orElseThrow();
            toolRoutes.put(link.releaseToolBindingId(),
                    link.refundTarget().isPresent()
                    ? new ExecutionRegistration.PgRefundRoute(actual.toolName(), actual.tool().provider(),
                            "sha256:" + actual.implementationDigest(),
                            link.refundTarget().orElseThrow().resourceBindingId(),
                            link.refundTarget().orElseThrow().operationNamespace())
                    : new ExecutionRegistration.ReadRoute(actual.toolName(), actual.tool().provider(),
                            "sha256:" + actual.implementationDigest(), ManagedV2Fixture.READ_RESOURCE));
        }
        ExecutionRegistration captured = new ExecutionRegistration(release.digest(),
                Map.of("orders", resource, ManagedV2Fixture.READ_RESOURCE, readResource), Map.of(MODEL, model), defaults,
                modelRoutes, toolRoutes);
        captured.validateRelease(release);
        if (executionRegistration != null && !executionRegistration.equals(captured)) {
            throw new IllegalStateException("Fixture changed its original execution registration");
        }
        fixture.deployment = fixture.deployment.withExecutionRegistration(captured);
        executionRegistration = captured;
        retain(captured.schema(), captured.bytes());
        return publication.rebind(fixture);
    }

    @Override
    public SessionBindingResolver.Prepared prepareSession(TrustedOwner owner, ReleaseManifest release,
            String definitionDigest, EffectiveProfile effectiveProfile) {
        open();
        if (!owner.currentAuthority().test(TrustedOwner.Action.CREATE_SESSION)
                || !release.digest().equals(publication.manifest().digest())) {
            throw new IllegalArgumentException("Unregistered Session resolution");
        }
        CredentialSlot refundCredential =
                require(release.credentialSlots().get("refund-slot"), "refund credential slot");
        ModelBinding declaredModel = require(release.modelBindings().get(MODEL), "model binding");
        CredentialSlot modelCredential =
                require(release.credentialSlots().get(declaredModel.credentialSlot()), "model credential slot");
        ResourceBinding resource = new ResourceBinding("orders", target.authorityId(), target.tenantId(),
                target.applicationId(), account, "orders", "refund-slot",
                new CredentialRef("credentials", "refund-logical"),
                refundCredential.resolverContract().content().digest(), "refund-target");
        CredentialSlot readCredential =
                require(release.credentialSlots().get(ManagedV2Fixture.READ_CREDENTIAL), "order read credential slot");
        ResourceBinding readResource = new ResourceBinding(ManagedV2Fixture.READ_RESOURCE, target.authorityId(),
                target.tenantId(), target.applicationId(), account, "orders", ManagedV2Fixture.READ_CREDENTIAL,
                new CredentialRef("credentials", "order-read-logical"),
                readCredential.resolverContract().content().digest(), ManagedV2Fixture.READ_AUDIENCE);
        ResolvedModelBinding model = new ResolvedModelBinding(MODEL, "in-process:" + MODEL, "integration-test-model",
                "in-process-no-secret", declaredModel.credentialSlot(),
                new CredentialRef("credentials", "model-logical"), modelCredential
                    .resolverContract()
                    .content()
                    .digest(), modelCredential.audience());
        var blocks = new LinkedHashMap<String, SessionBindingResolver.Block>();
        for (Blob blob : SessionBindingResolver.Prepared.requiredBlobs(release)) {
            blocks.putIfAbsent(blob.digest(), new SessionBindingResolver.Block(RAW, content(blob.digest(), RAW)));
        }
        blocks.putIfAbsent(defaults.content().digest(),
                new SessionBindingResolver.Block(RAW, content(defaults.content().digest(), RAW)));
        return SessionBindingResolver.Prepared.closed(release, Objects.requireNonNull(executionRegistration),
                definitionDigest, effectiveProfile,
                Map.of("orders", resource, ManagedV2Fixture.READ_RESOURCE, readResource), Map.of(MODEL, model), defaults,
                List.copyOf(blocks.values()));
    }

    @Override
    public void verifySessionBinding(SessionBinding frozen, ExecutionRegistration originalRegistration) {
        originalRegistration.validateSessionBinding(frozen);
        if (!originalRegistration.equals(executionRegistration)) {
            throw new IllegalArgumentException("Original execution registration differs");
        }
        open();
        ReleaseManifest release = publication.manifest();
        CredentialSlot refundCredential =
                require(release.credentialSlots().get("refund-slot"), "refund credential slot");
        ModelBinding declaredModel = require(release.modelBindings().get(MODEL), "model binding");
        CredentialSlot modelCredential =
                require(release.credentialSlots().get(declaredModel.credentialSlot()), "model credential slot");
        ResourceBinding resource = new ResourceBinding("orders", target.authorityId(), target.tenantId(),
                target.applicationId(), account, "orders", "refund-slot",
                new CredentialRef("credentials", "refund-logical"),
                refundCredential.resolverContract().content().digest(), "refund-target");
        CredentialSlot readCredential =
                require(release.credentialSlots().get(ManagedV2Fixture.READ_CREDENTIAL), "order read credential slot");
        ResourceBinding readResource = new ResourceBinding(ManagedV2Fixture.READ_RESOURCE, target.authorityId(),
                target.tenantId(), target.applicationId(), account, "orders", ManagedV2Fixture.READ_CREDENTIAL,
                new CredentialRef("credentials", "order-read-logical"),
                readCredential.resolverContract().content().digest(), ManagedV2Fixture.READ_AUDIENCE);
        ResolvedModelBinding model = new ResolvedModelBinding(MODEL, "in-process:" + MODEL, "integration-test-model",
                "in-process-no-secret", declaredModel.credentialSlot(),
                new CredentialRef("credentials", "model-logical"), modelCredential
                    .resolverContract()
                    .content()
                    .digest(), modelCredential.audience());
        if (compatibilityRevoked || !frozen.releaseRef().equals(release.digest())
                || !frozen
            .resourceBindings()
            .equals(Map.of("orders", resource, ManagedV2Fixture.READ_RESOURCE, readResource))
                || !frozen.modelBindings().equals(Map.of(MODEL, model)) || !frozen.resolvedDefaults().equals(defaults)) {
            throw new IllegalArgumentException("Frozen Session differs from actual configured model/resource handles");
        }
    }

    @Override
    public ScopeContext sourceScope() {
        return source;
    }

    @Override
    public SecurityAuthority securityAuthority() {
        return new SecurityAuthority("integration-test-iam", "managed-v2");
    }

    @Override
    public ActorRef executor() {
        return executor;
    }

    @Override
    public Set<String> releaseRefs() {
        return Set.of(publication.manifest().digest());
    }

    public List<ToolLink> tools(String releaseRef) {
        publication(releaseRef);
        return tools;
    }

    @Override
    public List<ModelLink> models(String releaseRef) {
        publication(releaseRef);
        return models;
    }

    @Override
    public ReleaseManifest publication(String ref) {
        open();
        ReleaseManifest release = publication.manifest();
        if (!release.digest().equals(ref)) {
            throw new IllegalArgumentException("Pinned publication is unavailable");
        }
        return release;
    }

    @Override
    public Optional<TargetResource> readTarget(ReadDisclosureSource original, ResourceBinding resource) {
        open();
        if (!original.sourceCall().toolName().equals(ManagedV2Fixture.READ_TOOL)
                || !(original.sourceCall().input() instanceof ToolInput.Json)) {
            return Optional.empty();
        }
        String orderId;
        try {
            RawJsonValue input =
                    StrictJsonReader
                .read(original.sourceCall().input().raw().getBytes(StandardCharsets.UTF_8), 4096)
                .root();
            if (!(input instanceof RawJsonValue.ObjectValue object)
                    || !object.members().keySet().equals(Set.of("orderId"))
                    || !(object.members().get("orderId") instanceof RawJsonValue.StringValue value)) {
                return Optional.empty();
            }
            orderId = WireScalars.opaqueRef(value.value(), "orderId");
        } catch (IllegalArgumentException invalidSelector) {
            return Optional.empty();
        }
        return Optional.of(
                TargetResource.order(resource.targetAuthorityId(), resource.tenantId(), resource.applicationId(),
                        resource.accountId(), resource.namespace(), orderId));
    }

    @Override
    public RuntimeEvidence materializationRuntime(ReleaseManifest release, DurableStepEvidence actualStep,
            EffectInvocation actual) {
        open();
        if (compatibilityRevoked || EffectInvocation.current().orElse(null) != actual
                || !actual.operation().equals("DISPATCH") || !release.digest().equals(startup.releaseRef())
                || actualStep.runtimeGeneration() != runtimeGeneration
                || actual.observedBeginInvocationAcceptedAt().isBefore(startup.observedAt())) {
            throw new IllegalArgumentException("No current qualified runtime for this native materialization");
        }
        MaterialJoins.runtime(startup, compatibility, descriptor, release);
        return new RuntimeEvidence(startup, compatibility, descriptor);
    }

    @Override
    public DispatchInputs dispatch(PreparedCall original, EffectInvocation actual) {
        open();
        Objects.requireNonNull(original);
        Objects.requireNonNull(actual);
        if (compatibilityRevoked || EffectInvocation.current().orElse(null) != actual
                || !actual.operation().equals("DISPATCH")
                || !actual.runId().equals(original.source().occurrenceRef().runRef().runId())
                || !original.source().releaseRef().equals(startup.releaseRef())
                || actual.observedBeginInvocationAcceptedAt().isBefore(startup.observedAt())) {
            throw new IllegalArgumentException("Dispatch is not bound to this original Session and qualified runtime");
        }
        CredentialSlot credentialSlot = publication.manifest().credentialSlots().get("refund-slot");
        ResourceBinding resource = new ResourceBinding("orders", target.authorityId(), target.tenantId(),
                target.applicationId(), account, "orders", "refund-slot",
                new CredentialRef("credentials", "refund-logical"), credentialSlot
                    .resolverContract()
                    .content()
                    .digest(), credentialSlot.audience());
        if (!original.source().resourceBindingId().equals("orders") || !original.resource().accountId().equals(account)
                || !original.resource().targetAuthorityId().equals(target.authorityId())
                || !original.resource().tenantId().equals(target.tenantId())
                || !original.resource().applicationId().equals(target.applicationId())
                || !original.resource().namespace().equals("orders")) {
            throw new IllegalArgumentException("Dispatch changed the actual configured credential target");
        }
        CredentialResolutionEvidence credential = new CredentialResolutionEvidence(resource.credentialSlot(),
                resource.credentialRef().authorityId(), resource.credentialRef().logicalId(), account,
                target.authorityId(), resource.audience(), now());
        // Budget evidence comes from the bridge's original native reservation; this Host does not mint it.
        return new DispatchInputs(credential, startup, compatibility, descriptor);
    }

    @Override
    public byte[] content(String digest, String schema) {
        open();
        Stored owned = privateContent.get(digest);
        if (owned != null) {
            if (!owned.schema.equals(schema)) {
                throw new IllegalArgumentException("Exact content schema mismatch");
            }
            return owned.bytes.clone();
        }
        if (!RAW.equals(schema)) {
            throw new IllegalArgumentException("Unknown typed Host content");
        }
        byte[] value = publication.content(digest);
        if (!digest.equals(sha(value))) {
            throw new IllegalArgumentException("Original publication content changed");
        }
        return value.clone();
    }

    @Override
    public InputStream openArtifact(String digest) {
        open();
        if (!artifactLengths.containsKey(digest)) {
            throw new IllegalArgumentException("Unknown immutable artifact");
        }
        try {
            return digest.equals(runtimeDistribution)
                    ? Files.newInputStream(runtimeArchive)
                    : publication.openArtifact(digest);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public void retainArtifact(String digest, long verifiedLength, TurnRef owner) {
        open();
        Objects.requireNonNull(owner);
        if (!Objects.equals(artifactLengths.get(digest), verifiedLength)) {
            throw new IllegalArgumentException("Artifact length changed");
        }
        artifactOwners
            .computeIfAbsent(digest, ignored -> ConcurrentHashMap.newKeySet())
            .add(owner);
    }

    RuntimeDescriptor runtimeDescriptor() {
        return descriptor;
    }

    RuntimeAttestation startupAttestation() {
        return startup;
    }

    RuntimeCompatibility compatibility() {
        return compatibility;
    }

    long runtimeGeneration() {
        return runtimeGeneration;
    }

    void revokeCompatibility() {
        compatibilityRevoked = true;
    }

    int pinnedArtifactCount() {
        return artifactOwners.size();
    }

    private String retain(String schema, byte[] bytes) {
        String digest = sha(bytes);
        Stored next = new Stored(schema, bytes.clone());
        Stored prior = privateContent.putIfAbsent(digest, next);
        if (prior != null && (!prior.schema.equals(schema) || !Arrays.equals(prior.bytes, bytes))) {
            throw new IllegalArgumentException("Private content identity conflict");
        }
        return digest;
    }

    private static byte[] json(Object value) {
        return JSON.writeValueAsBytes(value);
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static String sha(byte[] value) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static <T> T require(T value, String what) {
        return Objects.requireNonNull(value, what);
    }

    private void open() {
        if (closed) {
            throw new IllegalStateException("Fixture Host is closed");
        }
    }

    private record Stored(String schema, byte[] bytes) {}

    private static RuntimeDescriptor.OsFamily osFamily() {
        String name = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (name.contains("mac")) {
            return RuntimeDescriptor.OsFamily.MACOS;
        }
        if (name.contains("win")) {
            return RuntimeDescriptor.OsFamily.WINDOWS;
        }
        if (name.contains("linux")) {
            return RuntimeDescriptor.OsFamily.LINUX;
        }
        throw new IllegalArgumentException("Unsupported actual test OS");
    }

    private static RuntimeDescriptor.Architecture architecture() {
        String name = System.getProperty("os.arch");
        if (name.equals("aarch64") || name.equals("arm64")) {
            return RuntimeDescriptor.Architecture.AARCH64;
        }
        if (name.equals("amd64") || name.equals("x86_64")) {
            return RuntimeDescriptor.Architecture.X86_64;
        }
        throw new IllegalArgumentException("Unsupported actual test architecture");
    }

    private static String archiveJavaHome(Path requested, Path archive) throws Exception {
        Path javaHome = requested.toRealPath();
        List<Path> paths;
        // Following symlinks captures their actual runtime bytes; cycles or unreadable paths fail closed.
        try (var walk = Files.walk(javaHome, FileVisitOption.FOLLOW_LINKS)) {
            paths = walk
                .filter(path -> !path.equals(javaHome))
                .sorted(Comparator.comparing(path -> javaHome.relativize(path).toString()))
                .toList();
        }
        if (paths.isEmpty() || !Files.isRegularFile(javaHome.resolve("release"))
                || !Files.isRegularFile(javaHome.resolve("lib/modules"))) {
            throw new IllegalArgumentException("Actual modular JDK tree is incomplete");
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var raw = Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW);
                var hashed = new DigestOutputStream(raw, digest);
                var zip = new ZipOutputStream(hashed)) {
            zip.setLevel(1);
            for (Path path : paths) {
                String name = javaHome.relativize(path).toString().replace(File.separatorChar, '/');
                boolean directory = Files.isDirectory(path);
                if (!directory && !Files.isRegularFile(path)) {
                    throw new IOException("Unsupported runtime distribution member");
                }
                ZipEntry entry = new ZipEntry(directory ? name + "/" : name);
                entry.setTime(0);
                zip.putNextEntry(entry);
                if (!directory) {
                    Files.copy(path, zip);
                }
                zip.closeEntry();
            }
        }
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        deleteArchive();
    }

    private void deleteArchive() throws IOException {
        Throwable failure = null;
        for (Path owned : List.of(runtimeArchive, archiveDirectory)) {
            try {
                Files.deleteIfExists(owned);
            } catch (IOException | RuntimeException | Error cleanup) {
                if (failure == null) {
                    failure = cleanup;
                } else if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
        }
        if (failure instanceof IOException io) {
            throw io;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }
}
