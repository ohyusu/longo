package io.github.ohyusu.longo.durable.conformance;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.RegisteredManagedRefundHost;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.sql.DataSource;

/**
 * External test publication/qualification writer. The production Host only reads these records.
 */
final class ManagedV2RegisteredFixture implements AutoCloseable {
    final ManagedV2Fixture fixture;
    final ManagedV2Publication publication;
    final RegisteredManagedRefundHost.Assembly assembly;
    final MeasuredRuntime measured;
    final RuntimeCompatibility compatibility;
    final Path files;
    private final RegisteredManagedRefundHost.Configuration configuration;
    private final Map<String, byte[]> originalReleaseClosure;
    private final List<ManagedV2Fixture> reopenedFixtures = new ArrayList<>();

    ManagedV2RegisteredFixture(DataSource targetDatabase, PostgresRefundAuthority target, ScopeContext source,
            ScopeContext targetScope, String account, ActorRef executor) throws Exception {
        fixture = ManagedV2Fixture.unbound(targetDatabase, targetScope, account, executor);
        publication = new ManagedV2Publication();
        publication.prepare(fixture);
        ReleaseManifest release = publication.manifest();
        originalReleaseClosure = publication.closure();
        files = Files.createTempDirectory("longo-registered-managed-host-");
        try {
            FileRetainedContent content = FileRetainedContent.open(Files.createDirectory(files.resolve("content")),
                    Files.createDirectory(files.resolve("pins")));
            SchemaContent defaults = publication.schemaContent("session-defaults",
                    bytes(Map.of("scope", "INTEGRATION_TEST_ONLY", "modelBinding", "managed-v2-test-model",
                            "resourceBinding", "orders")), "cfa.test.managed-v2-session-defaults/1");
            content.put(publication.content(defaults.content().digest()));
            measured = MeasuredRuntime.capture(files.resolve("content"), "cfa.test.managed-v2-runtime-environment/1",
                    "runtime-environment", List.of());
            ActorRef reviewer = new ActorRef("integration-test", "registered-host-reviewer", ActorRef.Kind.SERVICE);
            byte[] evidence = bytes(Map.of("scope", "INTEGRATION_TEST_ONLY", "releaseRef", release.digest(),
                    "runtimeDescriptorRef", measured.descriptor().digest(), "checks",
                    List.of("actual-complete-runtime-measurement", "exact-registered-model-and-read-handles",
                            "real-postgresql-role-configuration"), "excludedClaims",
                    List.of("production-qualification", "OS-isolation", "HA", "PITR")));
            String evidenceRef = content.put(evidence);
            compatibility = new RuntimeCompatibility(release.digest(), measured.descriptor().digest(), reviewer,
                    "integration-test-registered-host", Instant.now().truncatedTo(ChronoUnit.MICROS),
                    List.of(new Blob(evidenceRef, evidence.length, "application/json")));
            content.put(compatibility.bytes());
            Path registry = files.resolve("qualification-registry.json");
            Files.write(registry,
                    bytes(Map.of("schema", FileRuntimeQualificationReader.SCHEMA, "revision", "1", "records",
                            List.of(Map.of("compatibilityRef", compatibility.digest(), "status", "ACTIVE", "scope",
                                    "INTEGRATION_TEST_ONLY")))), StandardOpenOption.CREATE_NEW);
            var qualifications = FileRuntimeQualificationReader.open(registry, content, Set.of(reviewer),
                    FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
            var refundSlot = release.credentialSlots().get("refund-slot");
            ResourceBinding refund = target.resourceBinding("orders", refundSlot
                .resolverContract()
                .content()
                .digest());
            var readSlot = release.credentialSlots().get(ManagedV2Fixture.READ_CREDENTIAL);
            ResourceBinding read = new ResourceBinding(ManagedV2Fixture.READ_RESOURCE, targetScope.authorityId(),
                    targetScope.tenantId(), targetScope.applicationId(), account, "orders",
                    ManagedV2Fixture.READ_CREDENTIAL, new CredentialRef("credentials", "order-read-logical"),
                    readSlot.resolverContract().content().digest(), readSlot.audience());
            var modelSlot = release.credentialSlots().get("model-fixture");
            ResolvedModelBinding model = new ResolvedModelBinding("managed-v2-test-model",
                    "in-process:managed-v2-test-model", "integration-test-model", "in-process-no-secret",
                    "model-fixture", new CredentialRef("credentials", "model-logical"),
                    modelSlot.resolverContract().content().digest(), modelSlot.audience());
            var provider = ContributionIdentity.of("harness.agent:managed-v2-fixture", "1");
            var modelFactories = new AtomicInteger();
            var readFactories = new AtomicInteger();
            var deploymentFactories = new AtomicInteger();
            configuration = new RegisteredManagedRefundHost.Configuration(source,
                    new SecurityAuthority("integration-test-iam", "registered-managed-host"), executor, content,
                    measured, qualifications, compatibility.digest(), defaults,
                    Map.of("orders", refund, ManagedV2Fixture.READ_RESOURCE, read),
                    List.of(
                            new RegisteredManagedRefundHost.ModelRegistration("managed-v2-test-model", model, actual -> {
                                modelFactories.incrementAndGet();
                                if (!actual.equals(model)) {
                                    throw new IllegalArgumentException("Actual fixture model binding differs");
                                }
                                return fixture.modelHandle();
                            })),
                    List.of(
                            new RegisteredManagedRefundHost.ReadRegistration(ManagedV2Fixture.READ_TOOL,
                                    ManagedV2Fixture.READ_RESOURCE,
                                    actual -> {
                                        readFactories.incrementAndGet();
                                        if (!actual.equals(read)) {
                                            throw new IllegalArgumentException("Actual read account differs");
                                        }
                                        return fixture.readHandle();
                                    },
                                    (original, frozen) -> {
                                        var object = StrictJsonReader
                                            .read(original
                                                        .sourceCall()
                                                        .input()
                                                        .raw()
                                                        .getBytes(StandardCharsets.UTF_8), 4096)
                                            .root();
                                        if (!object.members().keySet().equals(Set.of("orderId"))
                                        || !(object.members().get("orderId") instanceof RawJsonValue.StringValue order)) {
                                            return Optional.empty();
                                        }
                                        return Optional.of(
                                                TargetResource.order(frozen.targetAuthorityId(), frozen.tenantId(),
                                                        frozen.applicationId(), frozen.accountId(), frozen.namespace(),
                                                        order.value()));
                                    })),
                    List.of(new ManagedRefundHost.ToolLink("refund", provider, ManagedV2Fixture.classDigest(), "refund",
                                    "orders", "refund"),
                            new ManagedRefundHost.ToolLink(ManagedV2Fixture.REVISED_REFUND_TOOL, provider,
                                    ManagedV2Fixture.classDigest(), ManagedV2Fixture.REVISED_REFUND_TOOL, "orders",
                                    "refund")));
            assembly = RegisteredManagedRefundHost.create(configuration, target, release, originalReleaseClosure, bindings -> {
                deploymentFactories.incrementAndGet();
                fixture.bindRegistered(bindings);
                return fixture.deployment;
            });
            fixture.deployment = assembly
                .catalog()
                .resolve(assembly.catalog().resolve(release.digest()).orElseThrow())
                .orElseThrow();
            if (modelFactories.get() != 1 || readFactories.get() != 1 || deploymentFactories.get() != 1) {
                throw new AssertionError("Actual registration factories must run exactly once");
            }
            if (!assembly.host().releaseRefs().equals(Set.of(release.digest()))) {
                throw new AssertionError("Host Release set differs from its actual registration");
            }
        } catch (Exception | Error failure) {
            try {
                close();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /**
     * A separate trusted test registrar withdraws the publication without rewriting historical Session evidence.
     */
    void revokeRuntimeQualification() throws Exception {
        Path registry = files.resolve("qualification-registry.json");
        byte[] revoked = bytes(Map.of("schema", FileRuntimeQualificationReader.SCHEMA, "revision", "2", "records",
                List.of(Map.of("compatibilityRef", compatibility.digest(), "status", "REVOKED", "scope",
                        "INTEGRATION_TEST_ONLY"))));
        Path staged = Files.createTempFile(files, "qualification-revoke-", ".tmp");
        try {
            Files.write(staged, revoked);
            Files.move(staged, registry, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    /**
     * Reopens the original deployment inputs with a new qualification reader. It deliberately
     * does not rewrite the external registry or issue a new approval after a database restore.
     */
    Reopened reopenWithCurrentQualification(DataSource targetDatabase,
            PostgresRefundAuthority target, ScopeContext targetScope, String account, ActorRef executor) {
        var unbound = ManagedV2Fixture.unbound(targetDatabase, targetScope, account, executor);
        reopenedFixtures.add(unbound);
        var current = FileRuntimeQualificationReader.open(files.resolve("qualification-registry.json"),
                configuration.content(), Set.of(compatibility.qualificationAuthority()),
                FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
        var models = configuration.models().stream().map(original ->
                new RegisteredManagedRefundHost.ModelRegistration(original.bindingId(), original.resolution(), actual -> {
                    if (!actual.equals(original.resolution())) {
                        throw new IllegalArgumentException("Actual fixture model binding differs");
                    }
                    return unbound.modelHandle();
                })).toList();
        var reads = configuration.reads().stream().map(original ->
                new RegisteredManagedRefundHost.ReadRegistration(original.bindingId(), original.resourceBindingId(),
                        actual -> {
                            if (!actual.equals(configuration.resources().get(original.resourceBindingId()))) {
                                throw new IllegalArgumentException("Actual read account differs");
                            }
                            return unbound.readHandle();
                        }, original.selector())).toList();
        var reopened = new RegisteredManagedRefundHost.Configuration(configuration.source(), configuration.security(),
                configuration.executor(), configuration.content(), configuration.measured(), current,
                configuration.compatibilityRef(), configuration.defaults(), configuration.resources(),
                models, reads, configuration.refunds());
        var result = RegisteredManagedRefundHost.create(reopened, target, publication.manifest(), originalReleaseClosure,
                bindings -> {
                    unbound.bindRegistered(bindings);
                    return unbound.deployment;
                });
        unbound.deployment = result.catalog().resolve(result.catalog().resolve(publication.manifest().digest())
                .orElseThrow()).orElseThrow();
        return new Reopened(result, unbound);
    }

    record Reopened(RegisteredManagedRefundHost.Assembly assembly, ManagedV2Fixture fixture) {}

    int modelExecutions() {
        return fixture.modelExecutions() + reopenedFixtures.stream().mapToInt(ManagedV2Fixture::modelExecutions).sum();
    }

    int readExecutions() {
        return fixture.readExecutions() + reopenedFixtures.stream().mapToInt(ManagedV2Fixture::readExecutions).sum();
    }

    private static byte[] bytes(Map<String, ?> value) {
        return InternalMaterialCodec.encode(value, 1_048_576).bytes();
    }

    @Override
    public void close() throws Exception {
        try (var paths = Files.walk(files)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
