import java.nio.file.LinkOption;
import java.sql.PreparedStatement;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.business.PostgresRefundDeployment;
import io.github.ohyusu.longo.durable.material.ActorRef;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.material.BusinessKey;
import io.github.ohyusu.longo.durable.material.MaterialEnvelope;
import io.github.ohyusu.longo.durable.material.MaterialProtection;
import io.github.ohyusu.longo.durable.material.BusinessOperationIdentity;
import io.github.ohyusu.longo.durable.material.RefundParameters;
import io.github.ohyusu.longo.durable.material.RuntimeCompatibility;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.durable.postgres.FileRetainedContent;
import io.github.ohyusu.longo.durable.postgres.FileRuntimeQualificationReader;
import io.github.ohyusu.longo.durable.postgres.MeasuredRuntime;
import io.github.ohyusu.longo.example.managed.OrdersDefinition;
import io.github.ohyusu.longo.example.managed.OrdersReleaseSpec;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.spec.SecretKeySpec;
import org.postgresql.ds.PGSimpleDataSource;

/** External test registrar/administrator. Never added to the service runtime classpath or package. */
public final class OrdersPackageFixture {
    private static final ActorRef A = actor("applicant", ActorRef.Kind.HUMAN);
    private static final ActorRef B = actor("approver", ActorRef.Kind.HUMAN);
    private static final ActorRef H = actor("executor", ActorRef.Kind.SERVICE);
    private static final ActorRef ADMIN = actor("target-admin", ActorRef.Kind.SERVICE);
    private static final ActorRef REVIEWER = actor("test-registrar", ActorRef.Kind.SERVICE);
    private static final String REQUEST = "orders-original-request";
    private static final String ORDER = "original-order";

    public static void main(String[] args) {
        try {
            if (!((args.length == 4 && List.of("prepare", "query").contains(args[0]))
                    || (args.length == 5 && args[0].equals("verify-prepared")))) {
                throw new IllegalArgumentException();
            }
            PreparedRelease release = PreparedRelease.load(Path.of(args[1]));
            OrdersReleaseSpec spec = OrdersReleaseSpec.read(release.definitionBytes());
            Path state = Path.of(args[2]).toRealPath();
            Path output = Path.of(args[3]).toAbsolutePath();
            var broker = database("LONGO_PACKAGE_TARGET_TEST_URL", "LONGO_PACKAGE_TARGET_USER", "LONGO_PACKAGE_TARGET_PASSWORD");
            var source = database("LONGO_PACKAGE_TEST_URL", "LONGO_PACKAGE_TEST_USER", "LONGO_PACKAGE_TEST_PASSWORD");
            String database = URI.create(env("LONGO_PACKAGE_TARGET_TEST_URL").substring(5)).getPath().substring(1);
            var binding = new PostgresRefundDeployment.Binding(database,
                    new PostgresRefundDeployment.Roles(env("LONGO_PACKAGE_OWNER_ROLE"), env("LONGO_PACKAGE_TARGET_USER"),
                            env("LONGO_PACKAGE_TEST_USER"), env("LONGO_PACKAGE_WORKLOAD_USER")));
            byte[] key = Base64.getDecoder().decode(env("LONGO_ORDERS_TARGET_MATERIAL_KEY"));
            if (key.length != 32) throw new IllegalArgumentException();
            var secret = new SecretKeySpec(key, "AES");
            Arrays.fill(key, (byte) 0);
            var writer = new MaterialEnvelope.KeyMaterial("orders-target-keys", "v1", secret);
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("orders-target-material", spec.target()),
                    writer, MaterialEnvelope.KeyRing.of(writer));
            var target = new PostgresRefundAuthority(broker, spec.target(), spec.accountId(), spec.source().authorityId(),
                    new PostgresRefundAuthority.TargetAccess(OrdersDefinition.RESOURCE_NAMESPACE,
                            OrdersDefinition.REFUND_CREDENTIAL, spec.targetBroker().authorityId(),
                            spec.targetBroker().logicalId(), OrdersDefinition.REFUND_AUDIENCE), protection, 10, binding);
            var identity = new BusinessKey(spec.target().authorityId(), spec.target().tenantId(),
                    spec.target().applicationId(), spec.operationNamespace(), REQUEST);
            var resource = TargetResource.order(spec.target().authorityId(), spec.target().tenantId(),
                    spec.target().applicationId(), spec.accountId(), OrdersDefinition.RESOURCE_NAMESPACE, ORDER);
            if (args[0].equals("prepare")) {
                Path contentDirectory = state.resolve("content");
                String borrowedArchive = null;
                if (Files.exists(contentDirectory, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isSymbolicLink(contentDirectory)
                            || !Files.isDirectory(contentDirectory, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IllegalArgumentException();
                    }
                    try (var files = Files.list(contentDirectory)) {
                        var existing = files.toList();
                        if (existing.size() != 1 || Files.isSymbolicLink(existing.getFirst())
                                || !Files.isRegularFile(existing.getFirst(), LinkOption.NOFOLLOW_LINKS)
                                || !existing.getFirst().getFileName().toString().matches("[0-9a-f]{64}")) {
                            throw new IllegalArgumentException();
                        }
                        borrowedArchive = "sha256:" + existing.getFirst().getFileName();
                    }
                } else {
                    Files.createDirectory(contentDirectory);
                }
                var content = FileRetainedContent.open(contentDirectory, Files.createDirectory(state.resolve("pins")));
                var measured = MeasuredRuntime.capture(contentDirectory, OrdersDefinition.RUNTIME_ENVIRONMENT_SCHEMA,
                        OrdersDefinition.RUNTIME_ENVIRONMENT_CODEC, List.of());
                if (borrowedArchive != null && !borrowedArchive.equals(measured.descriptor().distributionDigest())) {
                    throw new IllegalArgumentException();
                }
                // Finish the bounded actual-runtime retention before creating fixture business facts.
                seed(spec);
                target.verifyManagedDeployment(source);
                var request = target.createRefundRequest(A, identity, resource, new RefundParameters(ORDER, 100, 7));
                if (request.status() != PostgresRefundAuthority.Status.CONFIRMED) throw new IllegalStateException();
                byte[] evidence = bytes(Map.of("scope", "INTEGRATION_TEST_ONLY", "releaseRef", release.manifest().digest(),
                        "runtimeDescriptorRef", measured.descriptor().digest(), "checks",
                        List.of("actual-runtime-measurement", "actual-source-target-role-preflight", "original-authorized-request"),
                        "excludedClaims", List.of("production-qualification", "model-task-quality", "OS-isolation", "HA", "PITR")));
                String evidenceRef = content.put(evidence);
                var compatibility = new RuntimeCompatibility(release.manifest().digest(), measured.descriptor().digest(),
                        REVIEWER, "orders-package-integration-test", Instant.now().truncatedTo(ChronoUnit.MICROS),
                        List.of(new Blob(evidenceRef, evidence.length, "application/json")));
                content.put(compatibility.bytes());
                Path registry = state.resolve("qualification-registry.json");
                Files.write(registry, bytes(Map.of("schema", FileRuntimeQualificationReader.SCHEMA, "revision", "1",
                        "records", List.of(Map.of("compatibilityRef", compatibility.digest(), "status", "ACTIVE",
                                "scope", "INTEGRATION_TEST_ONLY")))), StandardOpenOption.CREATE_NEW);
                FileRuntimeQualificationReader.open(registry, content, Set.of(REVIEWER),
                        FileRuntimeQualificationReader.Use.INTEGRATION_TEST)
                        .requireActive(release.manifest().digest(), measured.descriptor().digest(), compatibility.digest());
                Files.write(output, bytes(Map.of("scope", "INTEGRATION_TEST_ONLY", "compatibilityRef", compatibility.digest(),
                        "runtimeDescriptorRef", measured.descriptor().digest(), "registry", registry.toString(),
                        "releaseRef", release.manifest().digest(), "refundRequestId", REQUEST,
                        "runtimeDistributionRef", measured.descriptor().distributionDigest(),
                        "runtimeDistributionBytes", Long.toString(Files.size(contentDirectory.resolve(
                                measured.descriptor().distributionDigest().substring(7)))))), StandardOpenOption.CREATE_NEW);
            } else if (args[0].equals("verify-prepared")) {
                Path original = Path.of(args[4]);
                if (Files.isSymbolicLink(original) || !Files.isRegularFile(original)) {
                    throw new IllegalArgumentException();
                }
                byte[] originalBytes = Files.readAllBytes(original);
                var value = JsonMapper.builder().build().readTree(originalBytes);
                if (!value.get("scope").asString().equals("INTEGRATION_TEST_ONLY")
                        || !value.get("releaseRef").asString().equals(release.manifest().digest())
                        || !value.get("refundRequestId").asString().equals(REQUEST)) {
                    throw new IllegalArgumentException();
                }
                Path contentDirectory = state.resolve("content");
                var content = FileRetainedContent.open(contentDirectory, state.resolve("pins"));
                // Re-measure the actual complete runtime and verify the original immutable archive.
                // This does not issue a new compatibility, request or target fact.
                var measured = MeasuredRuntime.capture(contentDirectory, OrdersDefinition.RUNTIME_ENVIRONMENT_SCHEMA,
                        OrdersDefinition.RUNTIME_ENVIRONMENT_CODEC, List.of());
                if (!measured.descriptor().digest().equals(value.get("runtimeDescriptorRef").asString())
                        || !measured.descriptor().distributionDigest().equals(value.get("runtimeDistributionRef").asString())
                        || Files.size(contentDirectory.resolve(measured.descriptor().distributionDigest().substring(7)))
                                != Long.parseLong(value.get("runtimeDistributionBytes").asString())) {
                    throw new IllegalStateException();
                }
                FileRuntimeQualificationReader.open(Path.of(value.get("registry").asString()), content,
                        Set.of(REVIEWER), FileRuntimeQualificationReader.Use.INTEGRATION_TEST)
                        .requireActive(release.manifest().digest(), measured.descriptor().digest(),
                                value.get("compatibilityRef").asString());
                target.verifyManagedDeployment(source);
                var request = target.checkRefundRequest(A, identity, resource, new RefundParameters(ORDER, 100, 7));
                if (request.status() != PostgresRefundAuthority.Status.CONFIRMED
                        || target.authorizeReadDisclosure(resource, A).status() != PostgresRefundAuthority.Status.CONFIRMED
                        || target.authorizeReadDisclosure(resource, H).status() != PostgresRefundAuthority.Status.CONFIRMED) {
                    throw new IllegalStateException();
                }
                Files.write(output, originalBytes, StandardOpenOption.CREATE_NEW);
            } else {
                target.verifyManagedDeployment(source);
                String intent;
                try (var c = broker.getConnection(); var s = c.prepareStatement(
                        "SELECT intent_ref FROM cfa_refund.refund_receipt WHERE authority_id=? AND tenant_id=? "
                        + "AND application_id=? AND operation_namespace=? AND business_key=? AND state='COMMITTED'")) {
                    s.setQueryTimeout(10);
                    bind(s, spec.target().authorityId(), spec.target().tenantId(), spec.target().applicationId(),
                            spec.operationNamespace(), REQUEST);
                    try (var row = s.executeQuery()) {
                        if (!row.next()) throw new IllegalStateException();
                        intent = row.getString(1);
                        if (row.next()) throw new IllegalStateException();
                    }
                }
                var answer = target.queryRefund(new BusinessOperationIdentity(identity, intent), resource, H);
                if (answer.status() != PostgresRefundAuthority.Status.CONFIRMED) throw new IllegalStateException();
                var original = answer.value().orElseThrow();
                Files.createDirectory(output);
                Files.write(output.resolve("target-receipt.json"), original.receipt().bytes(), StandardOpenOption.CREATE_NEW);
                Files.write(output.resolve("refund-result.json"), original.result().bytes(), StandardOpenOption.CREATE_NEW);
                Files.write(output.resolve("dispatch-evidence.json"), original.dispatch().bytes(), StandardOpenOption.CREATE_NEW);
            }
            System.out.println("ORDERS_PACKAGE_FIXTURE_CONFIRMED " + args[0]);
        } catch (Exception failure) {
            // Driver exceptions may contain connection configuration; report only a fixed fixture failure.
            System.err.println("ORDERS_PACKAGE_FIXTURE_FAILED");
            System.exit(1);
        }
    }

    private static void seed(OrdersReleaseSpec spec) throws Exception {
        var admin = database("LONGO_PACKAGE_TARGET_TEST_URL", "LONGO_PACKAGE_ADMIN_USER", "LONGO_PACKAGE_ADMIN_PASSWORD");
        try (Connection c = admin.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var q = c.prepareStatement("SELECT count(*) FROM cfa_refund.security_guard")) {
                    q.setQueryTimeout(10);
                    try (var r = q.executeQuery()) {
                        if (!r.next() || r.getLong(1) != 0) throw new IllegalStateException();
                    }
                }
                execute(c, "INSERT INTO cfa_refund.security_guard VALUES(?,?,?,0)",
                        spec.target().authorityId(), spec.target().tenantId(), spec.target().applicationId());
                for (Grant grant : List.of(new Grant(H, "REFUND_DISCLOSE", null), new Grant(H, "TARGET_EXECUTE", null),
                        new Grant(H, "TARGET_RECONCILE", null), new Grant(H, "TARGET_REGISTER_APPROVAL", null),
                        new Grant(ADMIN, "TARGET_ADMIN", null), new Grant(A, "REFUND_REQUEST", 1000L),
                        new Grant(A, "REFUND_DISCLOSE", null), new Grant(B, "REFUND_APPROVE", 1000L))) {
                    execute(c, "INSERT INTO cfa_refund.permission_grant VALUES(?,?,?,?,?,?,?,?,?,?,true)",
                            spec.target().authorityId(), spec.target().tenantId(), spec.target().applicationId(),
                            grant.actor().issuerId(), grant.actor().subjectId(), grant.actor().kind().name(),
                            grant.action(), spec.accountId(), "CNY", grant.limit());
                }
                execute(c, "INSERT INTO cfa_refund.orders VALUES(?,?,?,?,?,'CNY',500,7)", spec.target().authorityId(),
                        spec.target().tenantId(), spec.target().applicationId(), spec.accountId(), ORDER);
                c.commit();
            } finally {
                c.rollback();
            }
        }
    }

    private record Grant(ActorRef actor, String action, Long limit) {}
    private static ActorRef actor(String subject, ActorRef.Kind kind) { return new ActorRef("orders-package-auth", subject, kind); }
    private static byte[] bytes(Map<String, ?> value) { return InternalMaterialCodec.encode(value, 1_048_576).bytes(); }
    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException();
        return value;
    }
    private static PGSimpleDataSource database(String url, String user, String password) {
        var result = new PGSimpleDataSource();
        result.setURL(env(url)); result.setUser(env(user)); result.setPassword(env(password));
        result.setConnectTimeout(3); result.setSocketTimeout(20);
        return result;
    }
    private static void execute(Connection c, String sql, Object... values) throws Exception {
        try (var s = c.prepareStatement(sql)) { s.setQueryTimeout(10); bind(s, values); s.executeUpdate(); }
    }
    private static void bind(PreparedStatement s, Object... values) throws Exception {
        for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
    }
}
