package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import java.io.File;
import java.util.Locale;
import java.util.function.BiFunction;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.ReadResourceContract;
import java.util.Set;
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
final class ManagedV1Publication {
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

    ManagedV1Publication() throws Exception {
        String configured = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        for (String entry : configured.split(File.pathSeparator)) {
            Path path = Path.of(entry).toRealPath();
            String id = String.format(Locale.ROOT, "classpath-%04d", classpath.size());
            byte[] bytes = Files.isDirectory(path) ? directoryArchive(path) : Files.readAllBytes(path);
            classpath.add(Map.of("artifactId", id, "content", blob(bytes, "application/java-archive")));
            artifactIds.putIfAbsent(path, id);
        }
    }

    PublishedRelease publish(ManagedV1Fixture fixture) throws Exception {
        return publish(fixture, (release, deployment) -> deployment);
    }

    /**
     * The optional test adapter registers actual handles without changing the authored Release bytes.
     */
    PublishedRelease publish(ManagedV1Fixture fixture,
            BiFunction<ReleaseManifest, DurableAgentDeployment,
            DurableAgentDeployment> registration) throws Exception {
        if (Runtime.version().feature() < 21) {
            throw new IllegalStateException("Managed release fixture requires actual Java 21 or later");
        }
        Map<String, Object> model = new TreeMap<>();
        model.put("implementation", implementation(ManagedV1Fixture.class.getName() + "$1", "cfa.agent-model.v1"));
        model.put("providerId", "managed-v1-test-model");
        model.put("modelId", "managed-v1-test-model");
        model.put("selectorAssurance", "MUTABLE_PROVIDER_SELECTOR");
        model.put("credentialSlot", "model-fixture");
        model.put("capabilityContract", contract("model-capability", Map.of("toolCalling", true, "streaming", false)));
        model.put("options", contract("model-options", Map.of("responseWindowSeconds", "30")));
        model.put("endpointContract", contract("model-endpoint", Map.of("kind", "IN_PROCESS_DETERMINISTIC_FIXTURE")));
        model.put("recoveryContract", contract("model-recovery", Map.of("kind", "MANUAL", "automaticAttempts", "1")));
        model.put("costPolicy", contract("model-cost", Map.of("kind", "NO_EXTERNAL_PROVIDER", "cost", "0")));
        Map<String, Object> tools = new TreeMap<>();
        tools.put("lookup_first", readTool("first"));
        tools.put("lookup_second", readTool("second"));
        Map<String, Object> policies = new TreeMap<>();
        for (String kind : List.of("step", "context", "approval", "finalization")) {
            policies.put(kind,
                    Map.of("implementation", implementation(ManagedV1Fixture.class.getName(), "cfa.fixture-host.v1"),
                            "configuration",
                            contract("policy-" + kind,
                                    Map.of("policy", kind, "assembly", "AgentHarness.builder().build()"))));
        }
        Map<String, Object> definition = contract("definition",
                Map.of("agentId", fixture.deployment.agent().id().value(), "version",
                        fixture.deployment.agent().version(), "instructions", fixture.deployment
                            .agent()
                            .instructions(), "modelId", "managed-v1-test-model", "tools",
                        List.of("lookup_first", "lookup_second")));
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
        Map<String, Object> resource = Map.of("kind", "READ_RESOURCE", "resolver",
                implementation(ManagedV1Fixture.class.getName(), "cfa.fixture-datasource.v1"), "contract",
                contract("read-resource", Map.of("table", "managed_v1_test.orders", "effect", "READ_ONLY")),
                "credentialSlot", "database-fixture");
        Map<String, Object> credentials = new TreeMap<>();
        credentials.put("model-fixture",
                Map.of("resolverContract", contract("model-credential", Map.of("kind", "IN_PROCESS_NO_SECRET")),
                        "audience", "managed-v1-test-model", "requiredActions", List.of("MODEL_INFER")));
        credentials.put("database-fixture",
                Map.of("resolverContract", contract("database-credential", Map.of("kind", "HOST_BOUND_DATASOURCE")),
                        "audience", "managed-v1-test-orders", "requiredActions", List.of("READ_RESOURCE")));
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String osFamily = os.contains("mac") ? "MACOS" : os.contains("win") ? "WINDOWS" : "LINUX";
        String arch = System.getProperty("os.arch");
        String architecture = arch.equals("aarch64") || arch.equals("arm64") ? "AARCH64" : "X86_64";
        Map<String, Object> manifest = new TreeMap<>();
        manifest.put("schema", "compileflow-agent.release/v1");
        manifest.put("definition", definition);
        manifest.put("executionArtifacts",
                Map.of("kind", "JVM_CLASSPATH_LOCK_V1", "classpath", classpath, "entrypoint",
                        implementation(ManagedV1ServiceProbe.class.getName(), "cfa.fixture-main.v1"), "platform",
                        Map.of("javaFeature", Integer.toString(Runtime.version().feature()), "osFamily", osFamily,
                                "architecture", architecture, "javaCompatibility",
                                "MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME", "nativeLibraries", List.of(),
                                "environmentContract", environment)));
        manifest.put("modelBindings", Map.of("managed-v1-test-model", model));
        manifest.put("toolBindings", tools);
        manifest.put("policies", policies);
        manifest.put("runtimeContract",
                Map.of("cfaAbi", "cfa.session.v1", "cfAbi", "cf.durable.v1", "processDefinition", processDefinition,
                        "requiredCodecIds", new ArrayList<>(codecs.keySet()), "recoveryContract", runtimeRecovery));
        manifest.put("resourceContracts", Map.of("orders", resource));
        manifest.put("credentialSlots", credentials);
        manifest.put("codecs", new TreeMap<>(codecs));
        byte[] bytes = canonical(manifest);
        return PublishedRelease.of(bytes, Map.copyOf(closure),
                registration.apply(ReleaseManifest.read(bytes), fixture.deployment));
    }

    /**
     * The fixture's original orders resource is deliberately governed by current source-owner READ.
     */
    static EffectDisclosure sourceOwnerReads(PublishedRelease published) {
        ReleaseManifest release = ReleaseManifest.read(published.manifest(), published.releaseRef());
        ReadResourceContract resource = (ReadResourceContract) release.resourceContracts().get("orders");
        return EffectDisclosure.ownerAuthorizedReads(Set.of(new EffectDisclosure.OwnerReadGrant(release, "lookup_first",
                        "orders", resource.contract().content().digest(), "database-fixture"),
                new EffectDisclosure.OwnerReadGrant(release, "lookup_second", "orders",
                        resource.contract().content().digest(), "database-fixture")));
    }

    String applicationArtifactDigest() throws Exception {
        Path location = Path
            .of(ManagedV1ServiceProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI())
            .toRealPath();
        String artifact = artifactIds.get(location);
        for (Map<String, Object> entry : classpath) {
            if (entry.get("artifactId").equals(artifact)) {
                return ((String) ((Map<?, ?>) entry.get("content")).get("digest")).substring("sha256:".length());
            }
        }
        throw new IllegalStateException("Actual application artifact not found");
    }

    private Map<String, Object> readTool(String order) throws Exception {
        Map<String, Object> result = new TreeMap<>();
        result.put("kind", "READ_TOOL");
        result.put("contract", contract("tool-" + order, Map.of("tool", "lookup_" + order, "orderId", order)));
        result.put("implementation", implementation(ManagedV1Fixture.class.getName(), "cfa.fixture-read-tool.v1"));
        result.put("prepareImplementation",
                implementation(ManagedV1Fixture.class.getName(), "cfa.fixture-read-prepare.v1"));
        result.put("inputSchema", contract("tool-input-schema", Map.of("type", "object", "additionalProperties", false)));
        result.put("outputSchema", contract("tool-output-schema", Map.of("type", "string")));
        result.put("resourceSlot", "orders");
        result.put("credentialSlot", "database-fixture");
        result.put("effectKind", "READ_ONLY");
        result.put("readContract",
                contract("tool-read-" + order,
                        Map.of("sql", "SELECT owner_label, amount_minor FROM managed_v1_test.orders WHERE order_id=?",
                                "orderId", order, "result", "owner_label:order_id:amount_minor")));
        result.put("observationIdentity", "RUN_EFFECT_ATTEMPT_EXACT_INPUT");
        result.put("recovery",
                Map.of("kind", "RETRY_READ_OBSERVATION", "maxAttempts", "1", "replaySemantics",
                        "NEW_OBSERVATION_RETAIN_ADOPTED_BYTES"));
        return result;
    }

    private Map<String, Object> contract(String id, Object value) throws Exception {
        return material(id, canonical(value), "application/json", "JCS_UTF8", "cfa.test." + id,
                canonical(Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "type", "object")));
    }

    private Map<String, Object> material(String id, byte[] bytes, String mediaType, String encoding, String schemaId,
            byte[] schema) throws Exception {
        Map<String, Object> implementation =
                implementation(ManagedV1Publication.class.getName(), "cfa.fixture-material-codec.v1");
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
            return "[" + String.join(",", list.stream().map(ManagedV1Publication::canonicalText).toList()) + "]";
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
