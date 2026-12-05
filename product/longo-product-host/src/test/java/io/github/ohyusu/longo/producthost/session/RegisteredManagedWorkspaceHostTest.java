package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.SessionAccess;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real publication/JVM material closure; no database, target write or production qualification. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegisteredManagedWorkspaceHostTest {
    @TempDir static Path root;
    private NativeWorkspacePublication publication;
    private RegisteredManagedWorkspaceHost.Configuration config;
    private RegisteredManagedWorkspaceHost.Registration registration;
    private RegisteredManagedWorkspaceHost.Assembly assembly;
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final AtomicBoolean foreignQualification = new AtomicBoolean(false);
    private final AtomicInteger factories = new AtomicInteger();
    private final AtomicInteger authorityCalls = new AtomicInteger();
    private EffectiveProfile profile;
    private RuntimeCompatibility compatibility;

    @BeforeAll void assembleRealClosure() throws Exception {
        root = root.toRealPath();
        var fixtureHost = new NativeWorkspaceConsumerTest.Host(root.resolve("fixture-retention"));
        var fixture = new NativeWorkspaceConsumerTest.Fixture(new PostgresManagedWorkspaceRuntime(fixtureHost));
        publication = new NativeWorkspacePublication(); publication.prepare(fixture);
        Path contentPath = Files.createDirectories(root.resolve("retained/content"));
        var content = FileRetainedContent.open(contentPath, Files.createDirectories(root.resolve("retained/pins")));
        var measured = MeasuredRuntime.capture(contentPath, "cfa.test.workspace-environment/1", "runtime-environment", List.of());
        byte[] review = NativeWorkspacePublication.canonical(Map.of("scope", "INTEGRATION_TEST_ONLY",
                "releaseRef", publication.manifest().digest(), "descriptorRef", measured.descriptor().digest()));
        var reviewBlob = new Blob(content.put(review), review.length, "application/json");
        compatibility = new RuntimeCompatibility(publication.manifest().digest(), measured.descriptor().digest(),
                new ActorRef("workspace-test-iam", "independent-review", ActorRef.Kind.SERVICE), "host-composition-test",
                Instant.now().truncatedTo(ChronoUnit.MICROS), List.of(reviewBlob));
        RuntimeQualificationReader qualifications = (release, descriptor, original) -> {
            if (!active.get() || !release.equals(compatibility.releaseRef())
                    || !descriptor.equals(compatibility.runtimeDescriptorRef()) || !original.equals(compatibility.digest()))
                throw new IllegalStateException("Qualification inactive or mismatched");
            var selected = foreignQualification.get()
                    ? new RuntimeCompatibility(compatibility.releaseRef(), compatibility.runtimeDescriptorRef(),
                    compatibility.qualificationAuthority(), "other-policy", compatibility.verifiedAt(), compatibility.evidence()) : compatibility;
            return new RuntimeQualificationReader.QualifiedRuntime(selected, Map.of(reviewBlob.digest(), review), 1);
        };
        SessionAccess access = (SessionAccess) Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                new Class<?>[]{SessionAccess.class}, (proxy, method, args) -> {
                    authorityCalls.incrementAndGet(); throw new AssertionError("Assembly must not access a Session");
                });
        var store = ProductResourceStore.initializeFresh(root.resolve("catalog"), Files.createDirectory(root.resolve("workspace")),
                ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
        config = new RegisteredManagedWorkspaceHost.Configuration(NativeWorkspaceConsumerTest.SOURCE,
                new SecurityAuthority("workspace-test-iam", "workspace-native-test"),
                new ActorRef("workspace-test-iam", "native-worker", ActorRef.Kind.SERVICE), store, access,
                NativeWorkspaceConsumerTest.EXECUTION_DOMAIN, (session, action) -> { throw new AssertionError("No resource execution"); },
                EffectDisclosure.DENY, content, measured, qualifications, Duration.ofDays(7));
        var releaseClosure = publication.closure();
        var defaults = publication.schemaContent("session-defaults", NativeWorkspacePublication.canonical(Map.of(
                "schema", "cfa.test.workspace-defaults/1", "kind", "FIXED_TEST_DEFAULTS")), "cfa.test.workspace-defaults/1");
        content.put(publication.content(defaults.content().digest()));
        var declared = publication.manifest().modelBindings().get("workspace-test-model");
        var credential = publication.manifest().credentialSlots().get(declared.credentialSlot());
        var model = new ResolvedModelBinding("workspace-test-model", "in-process:workspace-test-model", "integration-test-model",
                "in-process-no-secret", declared.credentialSlot(), new CredentialRef("test-credentials", "model"),
                credential.resolverContract().content().digest(), credential.audience());
        registration = new RegisteredManagedWorkspaceHost.Registration(publication.manifest(), releaseClosure,
                compatibility.digest(), defaults, Map.of("workspace-test-model", model), Map.of(), runtime -> {
                    factories.incrementAndGet(); return new NativeWorkspaceConsumerTest.Fixture(runtime).deployment;
                });
        assembly = RegisteredManagedWorkspaceHost.create(config, List.of(registration));
        try (var input = getClass().getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            profile = EffectiveProfile.withWorkspaceOperations(EffectiveProfile.withSessionForks(
                    ProfileReaderV1.readEffective(Objects.requireNonNull(input).readAllBytes(), 1_048_576),
                    EffectiveProfile.ForkLimits.standard()), 2);
        }
    }

    @AfterEach void resetQualification() { active.set(true); foreignQualification.set(false); }

    @Test void exactFactoryPublishesOnceAndCreatesBindingWithoutOpeningAuthorityOrWorkspace() {
        assertEquals(1, factories.get()); assertEquals(0, authorityCalls.get());
        var host = assembly.host(); var release = publication.manifest();
        assertFalse(host.supportsCommands());
        var owner = new TrustedOwner(NativeWorkspaceConsumerTest.ACTOR, "sha256:" + "a".repeat(64), action -> true);
        String definition = assembly.catalog().resolve(release.digest()).orElseThrow().value();
        var prepared = host.prepareSession(owner, release, definition, profile);
        assertEquals(release.digest(), prepared.executionRegistration().releaseRef());
        assertEquals(Set.of("write_file"), prepared.executionRegistration().toolRoutes().keySet());
        assertTrue(prepared.executionRegistration().resourceBindings().isEmpty());
        assertEquals(0, authorityCalls.get());
        assertThrows(IllegalArgumentException.class, () -> host.prepareSession(owner, release, "b".repeat(64), profile));
    }

    @Test void currentQualificationIsRequiredAgainAndCannotBeReplacedWithAnotherRecord() {
        active.set(false);
        assertThrows(IllegalStateException.class, () -> assembly.host().requireCurrentPublication(publication.manifest().digest()));
        active.set(true); foreignQualification.set(true);
        assertThrows(IllegalArgumentException.class, () -> assembly.host().requireCurrentPublication(publication.manifest().digest()));
    }

    @Test void duplicateReleasesAreRejectedBeforeExecutingAnotherFactory() {
        assertThrows(IllegalArgumentException.class,
                () -> RegisteredManagedWorkspaceHost.create(config, List.of(registration, registration)));
        assertEquals(1, factories.get());
    }

    @Test void originalReleaseAndCurrentCreationAuthorityAreRequired() {
        assertThrows(IllegalStateException.class, () -> assembly.host().publication("sha256:" + "0".repeat(64)));
        var denied = new TrustedOwner(NativeWorkspaceConsumerTest.ACTOR, "sha256:" + "a".repeat(64), action -> false);
        String definition = assembly.catalog().resolve(publication.manifest().digest()).orElseThrow().value();
        assertThrows(RuntimeException.class,
                () -> assembly.host().prepareSession(denied, publication.manifest(), definition, profile));
        assertEquals(0, authorityCalls.get());
    }

    @Test void commandConfigurationCannotGrantUndeclaredExecution() {
        assertThrows(IllegalArgumentException.class, () -> new RegisteredManagedWorkspaceHost.Registration(
                registration.release(), registration.retainedContent(), registration.compatibilityRef(),
                registration.defaults(), registration.models(), registration.readResources(),
                Map.of("write_file", target -> { throw new AssertionError("Undeclared runner must not be created"); }),
                registration.deploymentFactory()));
        assertEquals(1, factories.get());
    }
}
