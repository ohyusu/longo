package io.github.ohyusu.longo.durable.conformance;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.management.ManagementError;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicy;
import io.github.ohyusu.longo.api.management.ReleaseAdmissionPolicyUpdate;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * Source-only process test of the actual public Main and its explicit management authenticator.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_MAIN_TEST_URL", matches = ".+")
class ManagedMainManagementConformanceTest {
    private static final String POLICY = "/v1/management/release-admission-policy";
    private static final String COMMANDS = "/v1/management/commands/";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    @TempDir
    Path temporary;

    @Test
    void namedMainUsesIndependentManagementAuthenticationAndReplaysTheOriginalPolicyReceipt() throws Exception {
        DataSource database = ManagedV1ConsumerConformanceTest.database("LONGO_MANAGED_MAIN_TEST_URL");
        DurablePostgresFixture.migrate(database);
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_session_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo/session")
            .load()
            .migrate();
        ManagedV1Fixture.seed(database, "MAIN");
        assertThat(count(database, "SELECT count(*) FROM cfa_durable_application_domain")).isZero();
        Path metadata = temporary.resolve("publications.json");
        Path cleanup = temporary.resolve("cleanup.log");
        Path log = temporary.resolve("main.log");
        Properties config = new Properties();
        config.setProperty("metadata", metadata.toString());
        config.setProperty("cleanup", cleanup.toString());
        Path configuration = temporary.resolve("main.properties");
        try (var output = Files.newOutputStream(configuration)) {
            config.store(output, "Trusted Main integration fixture");
        }
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                ManagedServiceMain.class.getName(), ManagedMainManagementBootstrap.class.getName(),
                configuration.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
        byte[] bootstrapBytes = null, promotedBytes = null, laterBytes = null;
        String r1 = null, r2 = null;
        try {
            URI endpoint = awaitReady(process, log);
            var registration = JSON.readTree(Files.readAllBytes(metadata));
            assertThat(registration.path("pid").asString()).isEqualTo(Long.toString(process.pid()));
            r1 = registration.path("release1").asString();
            r2 = registration.path("release2").asString();
            assertThat(r1).isNotEqualTo(r2);
            assertThat(registration.path("binding1").asString()).isNotEqualTo(registration.path("binding2").asString());
            assertError(send(endpoint, "GET", POLICY, "main-business", null, null), 401,
                    ManagementError.Code.UNAUTHENTICATED);
            var initial = send(endpoint, "GET", POLICY, "main-manager", null, null);
            assertThat(initial.statusCode()).isEqualTo(200);
            bootstrapBytes = initial.body();
            var bootstrap = ManagementCodec.readPolicy(bootstrapBytes);
            assertThat(bootstrap.domainRef()).isEqualTo(ManagedMainManagementBootstrap.SCOPE);
            assertThat(bootstrap.revision()).isEqualTo(1);
            assertThat(bootstrap.origin()).isEqualTo(ReleaseAdmissionPolicy.Origin.BOOTSTRAP);
            assertThat(bootstrap.actor()).isEmpty();
            assertThat(bootstrap.defaultReleaseRef()).isEqualTo(r1);
            assertThat(Set.copyOf(bootstrap.admittedReleaseRefs())).isEqualTo(Set.of(r1, r2));
            byte[] promote = ManagementCodec.update(new ReleaseAdmissionPolicyUpdate(1, r2, List.of(r2))).bytes();
            assertError(send(endpoint, "PUT", POLICY, "main-reader", "promote-r2", promote), 403,
                    ManagementError.Code.FORBIDDEN);
            var promoted = send(endpoint, "PUT", POLICY, "main-manager", "promote-r2", promote);
            assertThat(promoted.statusCode()).isEqualTo(200);
            promotedBytes = promoted.body();
            var original = ManagementCodec.readReceipt(promotedBytes);
            assertThat(original.commandKey()).isEqualTo("promote-r2");
            assertThat(original.actor()).isEqualTo(ManagedMainManagementBootstrap.MANAGER);
            assertThat(original.policy().revision()).isEqualTo(2);
            assertThat(original.policy().defaultReleaseRef()).isEqualTo(r2);
            assertThat(original.policy().admittedReleaseRefs()).containsExactly(r2);
            var later = send(endpoint, "PUT", POLICY, "main-manager", "reopen-r1",
                    ManagementCodec.update(new ReleaseAdmissionPolicyUpdate(2, r1, List.of(r1, r2))).bytes());
            assertThat(later.statusCode()).isEqualTo(200);
            laterBytes = later.body();
            var changed = ManagementCodec.readReceipt(laterBytes);
            assertThat(changed.policy().revision()).isEqualTo(3);
            assertThat(changed.policyRef()).isNotEqualTo(original.policyRef());
            var current = send(endpoint, "GET", POLICY, "main-reader", null, null);
            assertThat(current.statusCode()).isEqualTo(200);
            assertThat(ManagementCodec.readPolicy(current.body())).isEqualTo(changed.policy());
            var replay = send(endpoint, "PUT", POLICY, "main-manager-rotated", "promote-r2", promote);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(replay.body()).containsExactly(promotedBytes);
            var lookup = send(endpoint, "GET", COMMANDS + "promote-r2", "main-reader", null, null);
            assertThat(lookup.statusCode()).isEqualTo(200);
            assertThat(lookup.body()).containsExactly(promotedBytes);
            assertError(send(endpoint, "PUT", POLICY, "main-manager", "promote-r2",
                            ManagementCodec.update(new ReleaseAdmissionPolicyUpdate(1, r1, List.of(r1))).bytes()), 409,
                    ManagementError.Code.KEY_INTENT_CONFLICT);
            assertThat(
                    count(database, "SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=?",
                            ManagedMainManagementBootstrap.SCOPE))
                .isEqualTo(3);
            assertThat(
                    count(database,
                            "SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=? AND "
                            + "actor_issuer=? AND actor_subject=? AND actor_kind=? AND command_key=? AND receipt_ref=?",
                            ManagedMainManagementBootstrap.SCOPE, original.actor().issuerId(),
                            original.actor().subjectId(), original.actor().kind().name(), "promote-r2",
                            digest(promotedBytes).substring(7)))
                .isEqualTo(1);
            assertThat(
                    count(database, "SELECT revision FROM cfa_release_admission_policy_head WHERE scope_id=?",
                            ManagedMainManagementBootstrap.SCOPE))
                .isEqualTo(3);
            for (String table :
                    List.of("cfa_durable_session_head", "cfa_durable_command", "cf_durable_run", "managed_v1_test.calls")) {
                assertThat(count(database, "SELECT count(*) FROM " + table)).as(table).isZero();
            }
            assertThat(Files.exists(cleanup)).isFalse();
        } finally {
            if (process.isAlive()) {
                process.destroy();
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                }
            }
            retainLog(log);
        }
        assertThat(process.isAlive()).isFalse();
        assertThat(Files.readAllLines(cleanup, StandardCharsets.UTF_8)).containsExactly("CLOSED");
        String evidence = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (evidence != null) {
            Path destination = Files.createDirectories(Path.of(evidence));
            Files.write(destination.resolve("main-management-bootstrap.policy"), bootstrapBytes,
                    StandardOpenOption.CREATE_NEW);
            Files.write(destination.resolve("main-management-promote.receipt"), promotedBytes,
                    StandardOpenOption.CREATE_NEW);
            Files.write(destination.resolve("main-management-later.receipt"), laterBytes, StandardOpenOption.CREATE_NEW);
            Files.write(destination.resolve("main-management-oracle.json"),
                    JSON.writeValueAsBytes(Map.of("scope", "INTEGRATION_TEST_ONLY", "entrypoint",
                            ManagedServiceMain.class.getName(), "pid", process.pid(), "release1", r1, "release2", r2,
                            "policyFacts", 3, "businessRuns", 0, "cleanupCount", 1)), StandardOpenOption.CREATE_NEW);
        }
    }

    private HttpResponse<byte[]> send(URI endpoint, String method, String path, String token, String key, byte[] body)
            throws Exception {
        var builder = HttpRequest
            .newBuilder(endpoint.resolve(path))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + token);
        if (key != null) {
            builder.header("Idempotency-Key", key);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.method(method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void assertError(HttpResponse<byte[]> response, int status, ManagementError.Code code) {
        assertThat(response.statusCode()).isEqualTo(status);
        var error = ManagementCodec.readError(response.body());
        assertThat(error.code()).isEqualTo(code);
        assertThat(error.admissionKnowledge()).isEqualTo(ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
    }

    private static URI awaitReady(Process process, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        do {
            if (Files.exists(log)) {
                if (Files.size(log) > 65_536) {
                    break;
                }
                for (String line : Files.readAllLines(log, StandardCharsets.UTF_8)) {
                    if (line.matches("READY http://127\\.0\\.0\\.1:[0-9]+")) {
                        return URI.create(line.substring(6));
                    }
                }
            }
            if (!process.isAlive()) {
                break;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Actual named Main did not reach READY; inspect bounded retained log");
    }

    private static long count(DataSource database, String sql, Object... arguments) throws Exception {
        try (var c = database.getConnection();
                var q = c.prepareStatement(sql)) {
            for (int i = 0; i < arguments.length; i++) {
                q.setObject(i + 1, arguments[i]);
            }
            try (var rows = q.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static String digest(byte[] bytes) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void retainLog(Path log) throws Exception {
        String evidence = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (evidence == null || !Files.exists(log)) {
            return;
        }
        byte[] bounded;
        try (var file = FileChannel.open(log, StandardOpenOption.READ)) {
            int size = (int) Math.min(file.size(), 65_536);
            file.position(file.size() - size);
            var buffer = ByteBuffer.allocate(size);
            while (buffer.hasRemaining() && file.read(buffer) >= 0) {
            }
            bounded = buffer.array();
        }
        String safe =
                new String(bounded, StandardCharsets.UTF_8).replaceAll("Bearer [^\\s\\\"]+", "Bearer [credential]");
        String password = System.getenv("LONGO_PROTOCOL_TEST_PASSWORD");
        if (password != null && !password.isEmpty()) {
            safe = safe.replace(password, "[database-credential]");
        }
        Files.writeString(Files.createDirectories(Path.of(evidence)).resolve("main-management.log"), safe,
                StandardCharsets.UTF_8);
    }
}
