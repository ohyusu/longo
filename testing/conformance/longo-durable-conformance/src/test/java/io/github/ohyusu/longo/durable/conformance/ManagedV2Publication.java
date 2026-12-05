package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.business.PostgresRefundToolContract;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.SchemaContent;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.Locale;
import java.util.Objects;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.service.PublishedRelease;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Actual test executable closure, independent of production manifest generation. No runtime qualification claim.
 */
final class ManagedV2Publication {
    private static final JsonMapper JSON = JsonMapper
        .builder()
        .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
        .disable(JsonWriteFeature.ESCAPE_NON_ASCII)
        .disable(JsonWriteFeature.ESCAPE_FORWARD_SLASHES)
        .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
        .build();
    private final Map<String, byte[]> closure = new LinkedHashMap<>();
    private final Map<Path, String> artifactIds = new LinkedHashMap<>();
    private final List<Map<String, Object>> classpath = new ArrayList<>();
    private final Map<String, Object> codecs = new TreeMap<>();
    private ReleaseManifest manifest;
    private Map<String, byte[]> publishedClosure;

    ManagedV2Publication() throws Exception {
        String configured = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        for (String entry : configured.split(File.pathSeparator)) {
            Path path = Path.of(entry).toRealPath();
            String id = String.format(Locale.ROOT, "classpath-%04d", classpath.size());
            byte[] bytes = Files.isDirectory(path) ? directoryArchive(path) : Files.readAllBytes(path);
            classpath.add(Map.of("artifactId", id, "content", blob(bytes, "application/java-archive")));
            artifactIds.putIfAbsent(path, id);
        }
    }

    PublishedRelease publish(ManagedV2Fixture fixture) throws Exception {
        prepare(fixture);
        return rebind(fixture);
    }

    void prepare(ManagedV2Fixture fixture) throws Exception {
        prepare(fixture, ManagedV2Fixture.class.getName() + "$1", Map.of("kind", "IN_PROCESS_DETERMINISTIC_FIXTURE"),
                Map.of("kind", "IN_PROCESS_NO_SECRET"), Map.of("kind", "NO_EXTERNAL_PROVIDER", "cost", "0"),
                ManagedV2ConsumerConformanceTest.class.getName());
    }

    void prepare(ManagedV2Fixture fixture, String actualModelClass, Map<String, Object> actualEndpointContract,
            Map<String, Object> actualCredentialContract, Map<String, Object> actualCostPolicy,
            String actualEntrypointClass) throws Exception {
        if (manifest != null) {
            throw new IllegalStateException("Publication already prepared");
        }
        if (Runtime.version().feature() < 21) {
            throw new IllegalStateException("Managed release fixture requires actual Java 21 or later");
        }
        Map<String, Object> model = new TreeMap<>();
        model.put("implementation", implementation(actualModelClass, "cfa.agent-model.v1"));
        model.put("providerId", "managed-v2-test-model");
        model.put("modelId", "managed-v2-test-model");
        model.put("selectorAssurance", "MUTABLE_PROVIDER_SELECTOR");
        model.put("credentialSlot", "model-fixture");
        model.put("capabilityContract", contract("model-capability", Map.of("toolCalling", true, "streaming", false)));
        model.put("options", contract("model-options", Map.of("responseWindowSeconds", "30")));
        model.put("endpointContract", contract("model-endpoint", actualEndpointContract));
        model.put("recoveryContract", contract("model-recovery", Map.of("kind", "MANUAL", "automaticAttempts", "1")));
        model.put("costPolicy", contract("model-cost", actualCostPolicy));
        Map<String, Object> tools = new TreeMap<>();
        tools.put(ManagedV2Fixture.READ_TOOL, readTool());
        Map<String, Object> refund = refundTool();
        tools.put("refund", refund);
        Map<String, Object> revisedRefund = new TreeMap<>(refund);
        // The same fixed target mutation has an independently published business purpose. This
        // distinction enters RefundIntent/P; it never changes the immutable external refund request.
        revisedRefund.put("businessSemantics",
                contract("refund-revised-semantics",
                        Map.of("currency", "CNY", "originalKey", "SUBMIT.metadata.refundRequestId", "mutation",
                                "exact expected order version", "receipt", "permanent original bytes", "proposalPurpose",
                                "RECONSIDER_PREVIOUSLY_REJECTED_PROPOSAL")));
        tools.put(ManagedV2Fixture.REVISED_REFUND_TOOL, revisedRefund);
        registerExact("submit-request", "cfa.submit-request/1");
        registerExact("respond-request", "cfa.respond-request/1");
        registerExact("step-context", "cfa.durable-materialization-observation/1");
        registerExact("conversation", "cfa.durable-effective-conversation/1");
        registerExact("provider-options", "cfa.durable-provider-options/1");
        registerExact("tool-input", "cfa.refund-parameters/1");
        registerExact("session-defaults", "cfa.test.managed-v2-session-defaults/1");
        registerExact("runtime-environment", "cfa.test.managed-v2-runtime-environment/1");
        Map<String, Object> policies = new TreeMap<>();
        for (String kind : List.of("step", "context", "approval", "finalization")) {
            Map<String, Object> configuration = new TreeMap<>();
            configuration.put("policy", kind);
            configuration.put("assembly", "AgentHarness.builder().build()");
            if (kind.equals("approval")) {
                configuration.put("approvalWindowMillis", Long.toString(fixture.approvalWindow.toMillis()));
            }
            policies.put(kind,
                    Map.of("implementation", implementation(ManagedV2Fixture.class.getName(), "cfa.fixture-host.v1"),
                            "configuration", contract("policy-" + kind, configuration)));
        }
        Map<String, Object> definition = contract("definition",
                Map.of("agentId", fixture.agent.id().value(), "version", fixture.agent.version(), "instructions",
                        fixture.agent.instructions(), "modelId", "managed-v2-test-model", "tools",
                        List.of(ManagedV2Fixture.READ_TOOL, "refund", ManagedV2Fixture.REVISED_REFUND_TOOL)));
        Map<String, Object> environment = contract("environment",
                Map.of("databaseContract", "two-dedicated-postgresql-domains", "timeZonePolicy", "UTC-instants",
                        "localePolicy", "root-locale"));
        byte[] process;
        try (InputStream source = DurableAgentProcess.class
            .getClassLoader()
            .getResourceAsStream("META-INF/longo/processes/durable-agent.tbbpm.xml")) {
            if (source == null) {
                throw new IllegalStateException("Missing actual bundled Process definition");
            }
            process = source.readAllBytes();
        }
        Map<String, Object> processDefinition = material("tbbpm", process, "application/xml", "EXACT_BYTES",
                "compileflow.tbbpm.xml",
                canonical(Map.of("syntax", "TBBPM_XML", "readerContract", "compileflow-tbbpm-parser")));
        Map<String, Object> runtimeRecovery = contract("runtime-recovery",
                Map.of("kind", "CF_DURABLE_EFFECT_RECEIPTS", "process", "durable-agent", "sessionFrameVersion", "3"));
        Map<String, Object> resource = Map.of("kind", "PG_REFUND_TARGET_V1", "resolver",
                implementation(ManagedV2Fixture.class.getName(), "cfa.fixture-datasource.v1"), "contract",
                contract("refund-resource", Map.of("table", "cfa_refund.orders", "effect", "WRITE")), "credentialSlot",
                "refund-slot");
        Map<String, Object> readResource = Map.of("kind", "READ_RESOURCE", "resolver",
                implementation(ManagedV2Fixture.class.getName(), "cfa.fixture-datasource.v1"), "contract",
                contract("order-read-resource",
                        Map.of("table", "cfa_refund.orders", "effect", "READ_ONLY", "namespace",
                                "authority/tenant/application/account/order", "permission", "REFUND_DISCLOSE",
                                "transaction", "JDBC_READ_ONLY")), "credentialSlot", ManagedV2Fixture.READ_CREDENTIAL);
        Map<String, Object> credentials = new TreeMap<>();
        credentials.put("model-fixture",
                Map.of("resolverContract", contract("model-credential", actualCredentialContract), "audience",
                        "managed-v2-test-model", "requiredActions", List.of("MODEL_INFER")));
        credentials.put("refund-slot",
                Map.of("resolverContract", contract("database-credential", Map.of("kind", "HOST_BOUND_DATASOURCE")),
                        "audience", "refund-target", "requiredActions",
                        List.of("TARGET_EXECUTE", "TARGET_RECONCILE", "TARGET_REGISTER_APPROVAL")));
        credentials.put(ManagedV2Fixture.READ_CREDENTIAL,
                Map.of("resolverContract",
                        contract("order-read-credential",
                                Map.of("kind", "HOST_BOUND_DATASOURCE_READ_ONLY_TRANSACTION", "authorization",
                                        "CURRENT_SERVICE_REFUND_DISCLOSE_GRANT", "databaseRoleIsolation",
                                        "NOT_CLAIMED_BY_TEST_FIXTURE")), "audience", ManagedV2Fixture.READ_AUDIENCE,
                        "requiredActions", List.of("READ_RESOURCE")));
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String osFamily = os.contains("mac") ? "MACOS" : os.contains("win") ? "WINDOWS" : "LINUX";
        String arch = System.getProperty("os.arch");
        String architecture = arch.equals("aarch64") || arch.equals("arm64") ? "AARCH64" : "X86_64";
        Map<String, Object> manifest = new TreeMap<>();
        manifest.put("schema", "compileflow-agent.release/v1");
        manifest.put("definition", definition);
        manifest.put("executionArtifacts",
                Map.of("kind", "JVM_CLASSPATH_LOCK_V1", "classpath", classpath, "entrypoint",
                        implementation(actualEntrypointClass, "cfa.fixture-main.v1"), "platform",
                        Map.of("javaFeature", Integer.toString(Runtime.version().feature()), "osFamily", osFamily,
                                "architecture", architecture, "javaCompatibility",
                                "MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME", "nativeLibraries", List.of(),
                                "environmentContract", environment)));
        manifest.put("modelBindings", Map.of("managed-v2-test-model", model));
        manifest.put("toolBindings", tools);
        manifest.put("policies", policies);
        manifest.put("runtimeContract",
                Map.of("cfaAbi", "cfa.session.v1", "cfAbi", "cf.durable.v1", "processDefinition", processDefinition,
                        "requiredCodecIds", new ArrayList<>(codecs.keySet()), "recoveryContract", runtimeRecovery));
        manifest.put("resourceContracts", Map.of("orders", resource, ManagedV2Fixture.READ_RESOURCE, readResource));
        manifest.put("credentialSlots", credentials);
        manifest.put("codecs", new TreeMap<>(codecs));
        byte[] exact = canonical(manifest);
        this.manifest = ReleaseManifest.read(exact);
        publishedClosure = Map.copyOf(closure);
    }

    String applicationArtifactDigest() throws Exception {
        Path location = Path
            .of(ManagedV2ConsumerConformanceTest.class.getProtectionDomain().getCodeSource().getLocation().toURI())
            .toRealPath();
        String artifact = artifactIds.get(location);
        for (Map<String, Object> entry : classpath) {
            if (entry.get("artifactId").equals(artifact)) {
                return ((String) ((Map<?, ?>) entry.get("content")).get("digest")).substring("sha256:".length());
            }
        }
        throw new IllegalStateException("Actual application artifact not found");
    }

    private Map<String, Object> readTool() throws Exception {
        Map<String, Object> result = new TreeMap<>();
        result.put("kind", "READ_TOOL");
        result.put("contract",
                contract("order-read-tool",
                        Map.of("operation", ManagedV2Fixture.READ_TOOL, "result",
                                "current order balance/version/currency", "writeAuthority", "NONE")));
        result.put("implementation", implementation(ManagedV2Fixture.class.getName(), "cfa.fixture-read-tool.v1"));
        result.put("prepareImplementation",
                implementation(ManagedV2Fixture.class.getName(), "cfa.fixture-read-prepare.v1"));
        result.put("inputSchema",
                contract("order-read-input-schema", JSON.readValue(ManagedV2Fixture.readInputSchema(), Map.class)));
        result.put("outputSchema",
                contract("order-read-output-schema", JSON.readValue(ManagedV2Fixture.readOutputSchema(), Map.class)));
        result.put("resourceSlot", ManagedV2Fixture.READ_RESOURCE);
        result.put("credentialSlot", ManagedV2Fixture.READ_CREDENTIAL);
        result.put("effectKind", "READ_ONLY");
        result.put("readContract",
                contract("order-read-contract",
                        Map.of("sql", ManagedV2Fixture.READ_SQL, "orderId", "order", "execution",
                                "READ_ONLY_TRANSACTION_WITH_CURRENT_SERVICE_PERMISSION", "refundParameters",
                                "derived only from original adopted observation; target rechecks at write")));
        result.put("observationIdentity", "RUN_EFFECT_ATTEMPT_EXACT_INPUT");
        result.put("recovery",
                Map.of("kind", "RETRY_READ_OBSERVATION", "maxAttempts", "1", "replaySemantics",
                        "NEW_OBSERVATION_RETAIN_ADOPTED_BYTES"));
        return result;
    }

    private Map<String, Object> refundTool() throws Exception {
        Map<String, Object> result = new TreeMap<>();
        result.put("kind", "PG_REFUND_EXACT");
        result.put("contract", contract("refund-tool", Map.of("operation", "refund", "currency", "CNY")));
        result.put("implementation",
                implementation("io.github.ohyusu.longo.durable.business.PostgresRefundAuthority",
                        "cfa.pg-refund.v1"));
        result.put("prepareImplementation",
                implementation("io.github.ohyusu.longo.durable.postgres.PostgresManagedRefundRuntime",
                        "cfa.pg-refund-prepare.v1"));
        result.put("queryImplementation",
                implementation("io.github.ohyusu.longo.durable.business.PostgresRefundAuthority",
                        "cfa.pg-refund-query.v1"));
        result.put("inputSchema",
                contract("tool-input-schema",
                        JSON.readValue(PostgresRefundToolContract.inputSchemaBytes(),
                                Map.class)));
        result.put("outputSchema",
                contract("tool-output-schema",
                        JSON.readValue(PostgresRefundToolContract.outputSchemaBytes(),
                                Map.class)));
        result.put("resourceSlot", "orders");
        result.put("credentialSlot", "refund-slot");
        result.put("effectKind", "WRITE");
        result.put("recoveryKind", "QUERY_ORIGINAL_PERMANENT_RECEIPT");
        result.put("businessSemantics",
                contract("refund-semantics",
                        Map.of("currency", "CNY", "originalKey", "SUBMIT.metadata.refundRequestId", "mutation",
                                "exact expected order version", "receipt", "permanent original bytes")));
        result.put("sqlTemplate",
                blob(PostgresRefundAuthority.sqlTemplateBytes(),
                        "text/plain"));
        return result;
    }

    private void registerExact(String id, String schemaId) throws Exception {
        Map<String, Object> implementation =
                implementation(ManagedV2Publication.class.getName(), "cfa.fixture-material-codec.v1");
        codecs.put(id,
                Map.of("schemaId", schemaId, "schemaRevision", "1", "encoding", "EXACT_BYTES", "schemaContent",
                        blob(canonical(Map.of("type", "object")), "application/json"), "reader", implementation,
                        "writer", implementation, "dependencyArtifactIds",
                        artifactIds.values().stream().distinct().sorted().toList()));
    }

    PublishedRelease rebind(ManagedV2Fixture fixture) {
        return PublishedRelease.of(manifest.bytes(), publishedClosure, fixture.deployment);
    }

    ReleaseManifest manifest() {
        return Objects.requireNonNull(manifest);
    }

    byte[] content(String digest) {
        byte[] bytes = closure.get(digest);
        if (bytes == null) {
            throw new IllegalArgumentException("Original fixture content unavailable");
        }
        return bytes.clone();
    }

    InputStream openArtifact(String digest) {
        return new ByteArrayInputStream(content(digest));
    }

    Map<String, byte[]> closure() {
        Map<String, byte[]> copy = new LinkedHashMap<>();
        closure.forEach((k, v) -> copy.put(k, v.clone()));
        return Map.copyOf(copy);
    }

    SchemaContent schemaContent(String id, byte[] bytes, String schemaId) {
        Map<String, Object> codec = (Map<String, Object>) codecs.get(id);
        if (codec == null || !schemaId.equals(codec.get("schemaId"))) {
            throw new IllegalArgumentException("Fixture schema codec unavailable");
        }
        String ref = "sha256:" + EvidenceDigests.sha256(bytes);
        closure.putIfAbsent(ref, bytes.clone());
        return new SchemaContent(schemaId, 1, id,
                new Blob(ref, bytes.length, "application/json"));
    }

    private Map<String, Object> contract(String id, Object value) throws Exception {
        return material(id, canonical(value), "application/json", "JCS_UTF8", "cfa.test." + id,
                canonical(Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "type", "object")));
    }

    private Map<String, Object> material(String id, byte[] bytes, String mediaType, String encoding, String schemaId,
            byte[] schema) throws Exception {
        Map<String, Object> implementation =
                implementation(ManagedV2Publication.class.getName(), "cfa.fixture-material-codec.v1");
        codecs.putIfAbsent(id,
                Map.of("schemaId", schemaId, "schemaRevision", "1", "encoding", encoding, "schemaContent",
                        blob(schema, "application/json"), "reader", implementation, "writer", implementation,
                        "dependencyArtifactIds", artifactIds.values().stream().distinct().sorted().toList()));
        return Map.of("schemaId", schemaId, "schemaRevision", "1", "codecId", id, "content", blob(bytes, mediaType));
    }

    private Map<String, Object> implementation(String className, String abi) throws Exception {
        Class<?> type = Class.forName(className, false, getClass().getClassLoader());
        Path location = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        String artifact = artifactIds.get(location);
        if (artifact == null) {
            throw new IllegalStateException("Actual implementation is outside the captured classpath");
        }
        return Map.of("artifactId", artifact, "entrypoint", className, "abi", abi);
    }

    private Map<String, Object> blob(byte[] bytes, String mediaType) throws Exception {
        String digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        closure.putIfAbsent(digest, bytes.clone());
        return Map.of("digest", digest, "byteLength", Integer.toString(bytes.length), "mediaType", mediaType);
    }

    /**
     * Exact bytes for the fixture contract reader; executable classes are already captured above.
     */
    static byte[] readContract(byte[] bytes, boolean json) {
        if (json) {
            StrictJsonReader.read(bytes, 1_048_576);
        }
        return bytes.clone();
    }

    /**
     * Independent no-number JCS writer for this fixture's ASCII-key/string/boolean object domain.
     */
    static byte[] canonical(Object value) {
        return canonicalText(value).getBytes(StandardCharsets.UTF_8);
    }

    private static String canonicalText(Object value) {
        if (value instanceof String text) {
            return JSON.writeValueAsString(text);
        }
        if (value instanceof Boolean bool) {
            return bool.toString();
        }
        if (value instanceof List<?> list) {
            return "[" + String.join(",", list.stream().map(ManagedV2Publication::canonicalText).toList()) + "]";
        }
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> ordered = new TreeMap<>();
            map.forEach((key, item) -> ordered.put((String) key, item));
            List<String> members = new ArrayList<>();
            ordered.forEach((key, item) -> members.add(JSON.writeValueAsString(key) + ":" + canonicalText(item)));
            return "{" + String.join(",", members) + "}";
        }
        throw new IllegalArgumentException("Fixture canonical domain excludes numbers, null and arbitrary objects");
    }

    private static byte[] directoryArchive(Path root) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream archive = new ZipOutputStream(bytes);
                var paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                String name = root.relativize(path).toString().replace(File.separatorChar, '/');
                ZipEntry entry = new ZipEntry(name);
                entry.setTime(315532800000L);
                archive.putNextEntry(entry);
                Files.copy(path, archive);
                archive.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
