package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.io.IOException;
import java.nio.file.StandardOpenOption;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionPrincipal.Permission;
import io.github.ohyusu.longo.http.SessionRequestAuthenticator;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.ManagedAgentService;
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
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import tools.jackson.databind.json.JsonMapper;

/**
 * Forked JVM around the actual service assembly; no substitute command authority or worker.
 */
public final class ManagedV1ServiceProbe implements ManagedServiceBootstrap {
    public ManagedV1ServiceProbe() {
    }

    @Override
    public ManagedServiceLaunch create(Path configuration) {
        Properties values = new Properties();
        try (InputStream input = Files.newInputStream(configuration)) {
            values.load(input);
            return prepareLaunch(Path.of(values.getProperty("credentials")),
                    Boolean.parseBoolean(values.getProperty("workers")),
                    Boolean.parseBoolean(values.getProperty("deployments")), values.getProperty("ownerSeed"),
                    Path.of(values.getProperty("cleanup")));
        } catch (Exception failure) {
            throw new IllegalStateException("Fixture launch assembly failed", failure);
        }
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 5) {
            throw new IllegalArgumentException(
                    "Expected readiness path, credentials path, workers, deployments and stable owner seed");
        }
        Path ready = Path.of(arguments[0]);
        Path credentials = Path.of(arguments[1]);
        String ownerSeed = WireScalars.opaqueRef(arguments[4], "ownerSeed");
        boolean workers = Boolean.parseBoolean(arguments[2]);
        boolean definitionsAvailable = Boolean.parseBoolean(arguments[3]);
        ManagedServiceLaunch launch = prepareLaunch(credentials, workers, definitionsAvailable, ownerSeed, null);
        try (AutoCloseable resources = launch.resources();
                ManagedAgentService service = ManagedAgentService.assemble(launch.domains(), launch.maximumDomains())) {
            service.start();
            try (SessionHttpServer http = new SessionHttpServer(service, launch.authenticator(), launch.bindAddress(),
                    launch.httpWorkers(), launch.httpQueueCapacity())) {
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    http.close();
                    service.close();
                    try {
                        resources.close();
                    } catch (Exception failure) {
                        System.err.println("Fixture cleanup failed");
                    }
                }, "managed-v1-probe-shutdown"));
                var readiness = service.readiness();
                if (readiness.state() != ManagedAgentService.State.RUNNING || readiness.ready() != workers) {
                    throw new IllegalStateException(
                            "Unexpected actual service readiness: state=" + readiness.state() + ", expectedWorkers="
                            + workers + ", runningDomains=" + readiness.runningDomains() + ", unhealthyDomains="
                            + readiness.unhealthyDomains());
                }
                Properties result = new Properties();
                result.setProperty("uri", http.uri().toString());
                result.setProperty("javaFeature", Integer.toString(Runtime.version().feature()));
                Path staging = ready.resolveSibling("ready-next.properties");
                try (var output = Files.newOutputStream(staging)) {
                    result.store(output, "Actual Managed service readiness");
                }
                Files.move(staging, ready, StandardCopyOption.ATOMIC_MOVE);
                new CountDownLatch(1).await();
            }
        }
    }

    private static ManagedServiceLaunch prepareLaunch(Path credentials, boolean workers, boolean definitionsAvailable,
            String seed, Path cleanup) throws Exception {
        String ownerSeed = WireScalars.opaqueRef(seed, "ownerSeed");
        ManagedV1Publication publication = new ManagedV1Publication();
        var domains = new ArrayList<ManagedDomain>();
        for (String label : List.of("A", "B")) {
            var database = ManagedV1ConsumerConformanceTest.database("LONGO_MANAGED_TEST_URL_" + label);
            ManagedV1Fixture fixture = new ManagedV1Fixture(database);
            var release = publication.publish(fixture);
            var catalog = ManagedReleaseCatalog.of(List.of(release));
            EffectiveProfile profile = profile(label, release.releaseRef());
            var sessionSettings = new SessionContractSettings(profile, release.releaseRef(),
                    "managed-v1-storage-" + label, 2, 128, 128, catalog,
                    (stableActor, ownerBinding, action) -> controlPermitted(ownerSeed, label, stableActor, ownerBinding,
                            action.name()), ManagedV1Publication.sourceOwnerReads(release));
            DurableAgentDeploymentSource definitions = definitionsAvailable ? catalog : binding -> Optional.empty();
            domains.add(ManagedDomain.of(DomainKey.of("tenant-" + label.toLowerCase(Locale.ROOT),
                    "read-orders"), "managed-v1-execution-" + label, database, sha256(
                    "independent-test-inbox-key-" + label), definitions, publication.applicationArtifactDigest(), new PostgresDurableAgentApplication.Settings(100,
                    32, 16, Duration.ofMillis(20)), sessionSettings, configuration -> configuration
                .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(1), "managed-v1-test"))
                .worker(
                        new DurableProcessEngineConfig.Worker(workers, null, Duration.ofSeconds(3),
                                Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))));
        }
        SessionRequestAuthenticator authenticator = token -> principal(readCredentials(credentials), token, ownerSeed);
        AutoCloseable resources =
                () -> {
            if (cleanup != null) {
                Files.writeString(cleanup, "CLOSED\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            }
        };
        return new ManagedServiceLaunch(domains, 2, authenticator, new InetSocketAddress("127.0.0.1", 0), 16, 64,
                resources);
    }

    private static Properties readCredentials(Path file) {
        Properties current = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            current.load(input);
        } catch (IOException failure) {
            return new Properties();
        }
        return current;
    }

    private static Optional<SessionPrincipal> principal(Properties current, String token, String ownerSeed) {
        String label = current.getProperty(token);
        if (!"A".equals(label) && !"B".equals(label)) {
            return Optional.empty();
        }
        return Optional.of(
                new SessionPrincipal("tenant-" + label.toLowerCase(Locale.ROOT), "read-orders",
                        new IntentActor("managed-test-issuer", "managed-test-user-" + ownerSeed, ActorKind.HUMAN),
                        "sha256:" + HexFormat
                            .of()
                            .formatHex(sha256("stable-owner-binding-" + label + "-" + ownerSeed)),
                        EnumSet.allOf(Permission.class)));
    }

    // This fixture's registered stable principals retain CANCEL permission for the entire run.
    // Credential rotation is exercised separately; this fixture makes no role-revocation claim.
    private static boolean controlPermitted(String seed, String domain, IntentActor actor, String ownerBinding,
            String action) {
        IntentActor expected = new IntentActor("managed-test-issuer", "managed-test-user-" + seed, ActorKind.HUMAN);
        String expectedOwner =
                "sha256:" + HexFormat.of().formatHex(sha256("stable-owner-binding-" + domain + "-" + seed));
        return expected.equals(actor) && expectedOwner.equals(ownerBinding) && "CANCEL_TURN".equals(action);
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String domain, String releaseRef) throws Exception {
        Map<String, Object> value;
        try (InputStream input =
                ManagedV1ServiceProbe.class.getResourceAsStream("/managed-v1/profile-template.value.json")) {
            if (input == null) {
                throw new IllegalStateException("Missing independent complete profile fixture");
            }
            value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
        }
        Map<String, Object> execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "managed-v1-transaction-" + domain);
        // This is a prospective integration-test input declaration, never a production qualification certificate.
        byte[] declaration = ManagedV1Publication.canonical(Map.of("kind", "INTEGRATION_CONFORMANCE_INPUT", "releaseRef",
                releaseRef, "javaRuntime", System.getProperty("java.runtime.version"), "javaVendor",
                System.getProperty("java.vendor"), "domain", domain));
        execution.put("qualificationRef",
                "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(declaration)));
        byte[] encoded = ManagedV1Publication.canonical(value);
        byte[] wrapper = ManagedV1Publication.canonical(Map.of("value", value, "digest",
                "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded))));
        return ProfileReaderV1.readEffective(wrapper, 1_048_576);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
