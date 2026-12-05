package io.github.ohyusu.longo.durable.conformance;

import java.security.NoSuchAlgorithmException;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.ManagedDomain;
import io.github.ohyusu.longo.service.ManagedReleaseCatalog;
import io.github.ohyusu.longo.service.ManagedServiceBootstrap;
import io.github.ohyusu.longo.service.ManagedServiceLaunch;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;

/**
 * Trusted fixture for the actual named Main; no alternate HTTP adapter or management authority.
 */
public final class ManagedMainManagementBootstrap implements ManagedServiceBootstrap {
    static final String SCOPE = "main-management-execution";
    static final IntentActor MANAGER = new IntentActor("main-test-issuer", "operator", ActorKind.HUMAN);
    private static final IntentActor USER = new IntentActor("main-test-issuer", "business-user", ActorKind.HUMAN);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public ManagedMainManagementBootstrap() {
    }

    @Override
    public ManagedServiceLaunch create(Path configuration) {
        try {
            Properties settings = new Properties();
            try (InputStream input = Files.newInputStream(configuration)) {
                settings.load(input);
            }
            Path metadata = Path.of(settings.getProperty("metadata"));
            Path cleanup = Path.of(settings.getProperty("cleanup"));
            var database = ManagedV1ConsumerConformanceTest.database("LONGO_MANAGED_MAIN_TEST_URL");
            var first = new ManagedV1Fixture(database, "1");
            var second = new ManagedV1Fixture(database, "2");
            var publication1 = new ManagedV1Publication();
            var publication2 = new ManagedV1Publication();
            var release1 = publication1.publish(first);
            var release2 = publication2.publish(second);
            if (release1.releaseRef().equals(release2.releaseRef()) || first.bindingDigest.equals(second.bindingDigest)) {
                throw new IllegalStateException(
                        "Actual fixture versions must retain distinct Release and Binding identities");
            }
            var catalog = ManagedReleaseCatalog.of(List.of(release1, release2));
            var policy = new SessionContractSettings(profile(release1.releaseRef()), release1.releaseRef(),
                    "main-management-content", 2, 8, 8, catalog, (actor, owner, action) -> actor.equals(USER),
                    EffectDisclosure.DENY);
            var domain = ManagedDomain
                .of(DomainKey.of("main-tenant", "main-app"), SCOPE, database, hash("main-management-test-key"), catalog, publication1.applicationArtifactDigest(), new PostgresDurableAgentApplication.Settings(100,
                        32, 16, Duration.ofMillis(20)), policy, config -> config
                    .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                    .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "main-management-test"))
                    .worker(
                            new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1)))
                .withReleaseAdmissionPolicy(Set.of(release1.releaseRef(), release2.releaseRef()));
            var launch = new ManagedServiceLaunch(List.of(domain), 1, token -> token.equals("main-business")
                    ? Optional.of(
                            new SessionPrincipal("main-tenant", "main-app", USER,
                                    "sha256:" + HexFormat.of().formatHex(hash("main-business-owner")),
                                    EnumSet.allOf(SessionPrincipal.Permission.class)))
                    : Optional.empty(), new InetSocketAddress("127.0.0.1", 0), 4, 16, () -> Files.writeString(cleanup,
                            "CLOSED\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND))
                .withManagementAuthenticator(token -> switch (token) {
                    case "main-manager", "main-manager-rotated" -> Optional.of(
                            new ManagementPrincipal("main-tenant", "main-app", MANAGER,
                                    EnumSet.allOf(ManagementPrincipal.Permission.class)));
                    case "main-reader" -> Optional.of(
                            new ManagementPrincipal("main-tenant", "main-app", MANAGER,
                                    Set.of(ManagementPrincipal.Permission.READ_OPERATIONS)));
                    default -> Optional.empty();
                });
            Path staging = metadata.resolveSibling(metadata.getFileName() + ".next");
            Files.write(staging,
                    JSON.writeValueAsBytes(Map.of("release1", release1.releaseRef(), "release2", release2.releaseRef(),
                            "binding1", first.bindingDigest, "binding2", second.bindingDigest, "scope", SCOPE, "pid",
                            Long.toString(ProcessHandle.current().pid()))), StandardOpenOption.CREATE_NEW);
            Files.move(staging, metadata, StandardCopyOption.ATOMIC_MOVE);
            return launch;
        } catch (Exception failure) {
            throw new IllegalStateException("Main management fixture assembly failed");
        }
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String release) throws Exception {
        Map<String, Object> value;
        try (InputStream input =
                ManagedMainManagementBootstrap.class.getResourceAsStream("/managed-v1/profile-template.value.json")) {
            if (input == null) {
                throw new IllegalStateException("Missing integration profile");
            }
            value = JSON.readValue(input.readAllBytes(), Map.class);
        }
        var execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "main-management-transaction");
        // Prospective integration input only, not a production qualification certificate.
        byte[] qualification = ManagedV1Publication.canonical(Map.of("kind", "INTEGRATION_CONFORMANCE_INPUT",
                "releaseRef", release, "domain", SCOPE, "javaRuntime", System.getProperty("java.runtime.version")));
        execution.put("qualificationRef",
                "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(qualification)));
        byte[] bytes = ManagedV1Publication.canonical(value);
        return ProfileReaderV1.readEffective(ManagedV1Publication.canonical(Map.of("value", value, "digest",
                        "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))),
                1_048_576);
    }

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
