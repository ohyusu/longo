package io.github.ohyusu.longo.durable.conformance;

import java.nio.charset.StandardCharsets;
import java.util.function.UnaryOperator;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.RegisteredManagedRefundHost;
import java.net.URI;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.sql.DataSource;

/**
 * External integration-only qualification registrar and actual two-endpoint handle factories.
 */
final class ManagedV3RegisteredFixture {
    final ManagedV2Fixture first, second;
    final ManagedV2Publication publication1, publication2;
    final RegisteredManagedRefundHost.Assembly assembly;
    final MeasuredRuntime measured;
    final Path oraclePath;
    private final Map<String, int[]> factoryCounts = new TreeMap<>();

    ManagedV3RegisteredFixture(DataSource targetDatabase, PostgresRefundAuthority target, ScopeContext source,
            ScopeContext targetScope, String account, ActorRef executor, Path directory, URI endpoint1, URI endpoint2,
            boolean includeSecond) throws Exception {
        this(targetDatabase, target, source, targetScope, account, executor, directory, endpoint1, endpoint2,
                includeSecond, UnaryOperator.identity(),
                ManagedV3ReleaseConformanceTest.Probe.class.getName());
    }

    ManagedV3RegisteredFixture(DataSource targetDatabase, PostgresRefundAuthority target, ScopeContext source,
            ScopeContext targetScope, String account, ActorRef executor, Path directory, URI endpoint1, URI endpoint2,
            boolean includeSecond, UnaryOperator<RuntimeQualificationReader> qualificationReader,
            String actualEntrypointClass) throws Exception {
        oraclePath = directory;
        FileRetainedContent content = FileRetainedContent.open(Files.createDirectories(directory.resolve("content")),
                Files.createDirectories(directory.resolve("pins")));
        measured = MeasuredRuntime.capture(directory.resolve("content"), "cfa.test.managed-v2-runtime-environment/1",
                "runtime-environment", List.of());
        String implementation = ManagedV3HttpModel.implementationDigest();
        first = ManagedV2Fixture.unbound(targetDatabase, targetScope, account, executor,
                new ManagedV3HttpModel(endpoint1), implementation);
        publication1 = publication(first, endpoint1, actualEntrypointClass);
        second = includeSecond
                ? ManagedV2Fixture.unbound(targetDatabase, targetScope, account, executor,
                        new ManagedV3HttpModel(endpoint2), implementation)
                : null;
        publication2 = includeSecond ? publication(second, endpoint2, actualEntrypointClass) : null;
        ActorRef reviewer = new ActorRef("integration-test", "multi-release-reviewer", ActorRef.Kind.SERVICE);
        RuntimeCompatibility qualification1 = qualification(directory, "r1", publication1, content, reviewer);
        RuntimeCompatibility qualification2 =
                includeSecond ? qualification(directory, "r2", publication2, content, reviewer) : null;
        List<Map<String, String>> records = new ArrayList<>();
        records.add(Map.of("compatibilityRef", qualification1.digest(), "status", "ACTIVE", "scope",
                "INTEGRATION_TEST_ONLY"));
        if (includeSecond) {
            records.add(Map.of("compatibilityRef", qualification2.digest(), "status", "ACTIVE", "scope",
                    "INTEGRATION_TEST_ONLY"));
        }
        Path registry = directory.resolve("qualification-registry.json");
        Path staged = Files.createTempFile(directory, "registry-", ".tmp");
        Files.write(staged,
                bytes(Map.of("schema", FileRuntimeQualificationReader.SCHEMA, "revision", includeSecond ? "2" : "1",
                        "records", records)));
        Files.move(staged, registry, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        RuntimeQualificationReader reader = Objects.requireNonNull(qualificationReader.apply(FileRuntimeQualificationReader.open(registry,
                content, Set.of(reviewer), FileRuntimeQualificationReader.Use.INTEGRATION_TEST)));
        List<RegisteredManagedRefundHost.Registration> registrations = new ArrayList<>();
        registrations.add(
                registration("r1", first, publication1, endpoint1, qualification1, target, source, targetScope, account,
                        executor, content, reader));
        if (includeSecond) {
            registrations.add(
                    registration("r2", second, publication2, endpoint2, qualification2, target, source, targetScope,
                            account, executor, content, reader));
        }
        assembly = RegisteredManagedRefundHost.create(target, registrations);
        first.deployment = assembly
            .catalog()
            .resolve(assembly.catalog().resolve(publication1.manifest().digest()).orElseThrow())
            .orElseThrow();
        if (includeSecond) {
            second.deployment = assembly
                .catalog()
                .resolve(assembly.catalog().resolve(publication2.manifest().digest()).orElseThrow())
                .orElseThrow();
        }
        factoryCounts.forEach((name, counts) -> {
            if (!Arrays.equals(counts, new int[] {1, 1, 1})) {
                throw new AssertionError("Actual " + name + " factories must execute exactly once");
            }
        });
        if (assembly.publications().size() != (includeSecond ? 2 : 1)) {
            throw new AssertionError("Unexpected Release routing set");
        }
    }

    private static ManagedV2Publication publication(ManagedV2Fixture fixture, URI endpoint,
            String actualEntrypointClass) throws Exception {
        ManagedV2Publication publication = new ManagedV2Publication();
        publication.prepare(fixture, ManagedV3HttpModel.class.getName(),
                Map.of("kind", "ACTUAL_LOOPBACK_HTTP_TEST_MODEL", "endpointUri", endpoint.toString()),
                Map.of("kind", "LOOPBACK_INTEGRATION_TEST_NO_SECRET"),
                Map.of("kind", "LOOPBACK_TEST_NO_PAID_PROVIDER", "cost", "0"), actualEntrypointClass);
        return publication;
    }

    private RuntimeCompatibility qualification(Path directory, String name, ManagedV2Publication publication,
            FileRetainedContent content, ActorRef reviewer) throws Exception {
        Path file = directory.resolve(name + ".compatibility");
        if (Files.exists(file)) {
            RuntimeCompatibility existing = RuntimeCompatibility.read(Files.readAllBytes(file));
            if (!existing.releaseRef().equals(publication.manifest().digest())
                    || !existing.runtimeDescriptorRef().equals(measured.descriptor().digest())) {
                throw new AssertionError("New JVM differs from the actual originally registered Release/runtime");
            }
            return existing;
        }
        byte[] evidence = bytes(Map.of("scope", "INTEGRATION_TEST_ONLY", "releaseRef", publication.manifest().digest(),
                "runtimeDescriptorRef", measured.descriptor().digest(), "checks",
                List.of("actual-complete-runtime-measurement", "loopback-http-model-handles", "target-SCRAM-roles"),
                "excludedClaims", List.of("production-qualification", "untrusted-OS-isolation", "HA", "PITR")));
        String ref = content.put(evidence);
        RuntimeCompatibility result = new RuntimeCompatibility(publication.manifest().digest(),
                measured.descriptor().digest(), reviewer, "integration-test-multi-release",
                Instant.now().truncatedTo(ChronoUnit.MICROS),
                List.of(new Blob(ref, evidence.length, "application/json")));
        content.put(result.bytes());
        Files.write(file, result.bytes(), StandardOpenOption.CREATE_NEW);
        return result;
    }

    private RegisteredManagedRefundHost.Registration registration(String name, ManagedV2Fixture fixture,
            ManagedV2Publication publication, URI endpoint, RuntimeCompatibility qualification,
            PostgresRefundAuthority target, ScopeContext source, ScopeContext targetScope, String account,
            ActorRef executor, FileRetainedContent content, RuntimeQualificationReader reader) {
        ReleaseManifest release = publication.manifest();
        Map<String, byte[]> originalReleaseClosure = publication.closure();
        SchemaContent defaults = publication.schemaContent("session-defaults",
                bytes(Map.of("scope", "INTEGRATION_TEST_ONLY", "version", name, "modelBinding", "managed-v2-test-model",
                        "resourceBinding", "orders")), "cfa.test.managed-v2-session-defaults/1");
        content.put(publication.content(defaults.content().digest()));
        ResourceBinding refund = target.resourceBinding("orders",
                release.credentialSlots().get("refund-slot").resolverContract().content().digest());
        var readSlot = release.credentialSlots().get(ManagedV2Fixture.READ_CREDENTIAL);
        ResourceBinding read = new ResourceBinding(ManagedV2Fixture.READ_RESOURCE, targetScope.authorityId(),
                targetScope.tenantId(), targetScope.applicationId(), account, "orders", ManagedV2Fixture.READ_CREDENTIAL,
                new CredentialRef("credentials", "order-read-logical"), readSlot
                    .resolverContract()
                    .content()
                    .digest(), readSlot.audience());
        var modelSlot = release.credentialSlots().get("model-fixture");
        ResolvedModelBinding model = new ResolvedModelBinding("managed-v2-test-model", endpoint.toString(),
                "integration-test-http-model", "loopback-no-secret", "model-fixture",
                new CredentialRef("credentials", "model-logical"), modelSlot.resolverContract().content().digest(),
                modelSlot.audience());
        var provider = ContributionIdentity.of("harness.agent:managed-v2-fixture", "1");
        int[] counts = new int[3];
        factoryCounts.put(name, counts);
        var config = new RegisteredManagedRefundHost.Configuration(source,
                new SecurityAuthority("integration-test-iam", "multi-release-host"), executor, content, measured, reader,
                qualification.digest(), defaults, Map.of("orders", refund, ManagedV2Fixture.READ_RESOURCE, read),
                List.of(
                        new RegisteredManagedRefundHost.ModelRegistration("managed-v2-test-model", model, actual -> {
                            counts[0]++;
                            if (!actual.equals(model)) {
                                throw new AssertionError("Actual endpoint resolution differs");
                            }
                            return fixture.modelHandle();
                        })),
                List.of(
                        new RegisteredManagedRefundHost.ReadRegistration(ManagedV2Fixture.READ_TOOL,
                                ManagedV2Fixture.READ_RESOURCE,
                                actual -> {
                                    counts[1]++;
                                    if (!actual.equals(read)) {
                                        throw new AssertionError("Actual read resolution differs");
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
                                ManagedV2Fixture.classDigest(), ManagedV2Fixture.REVISED_REFUND_TOOL, "orders", "refund")));
        return new RegisteredManagedRefundHost.Registration(release, originalReleaseClosure, config, bindings -> {
            counts[2]++;
            fixture.bindRegistered(bindings);
            return fixture.deployment;
        });
    }

    private static byte[] bytes(Map<String, ?> value) {
        return InternalMaterialCodec.encode(value, 1_048_576).bytes();
    }
}
