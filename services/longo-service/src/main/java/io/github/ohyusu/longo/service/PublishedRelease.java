package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.WorkspaceToolBinding;
import java.io.File;
import java.net.URISyntaxException;
import java.util.Locale;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.ReleaseManifestCodec;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipInputStream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Formal Release bytes and referenced content checked against an existing trusted Host deployment.
 * Checks cover publication identity, retained reference integrity and the explicit deployment checks described by
 * {@link #of(byte[], Map, DurableAgentDeployment)}. No manifest code is loaded or executed during validation.
 * @hidden
 */
public final class PublishedRelease {
    private static final int MAX_MANIFEST_BYTES = 262_144;
    private static final int MAX_CLOSURE_ENTRIES = 4_096;
    private static final long MAX_RETAINED_BYTES = 1_073_741_824L;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> SET_ARRAYS =
            Set.of("requiredCodecIds", "dependencyArtifactIds", "visibleToolBindingIds", "requiredActions");
    private static final Set<String> COUNTS = Set.of("byteLength", "schemaRevision", "javaFeature", "maxAttempts");
    private static final JsonOutputSchema SCHEMA = schema();
    private final byte[] manifest;
    private final Map<String, byte[]> closure;
    private final String releaseRef;
    private final DurableAgentBindingDigest binding;
    private final DurableAgentDeployment deployment;

    private PublishedRelease(byte[] canonicalManifest, Map<String, byte[]> content, DurableAgentDeployment deployment,
            boolean ownsContent) {
        this.deployment = Objects.requireNonNull(deployment, "deployment");
        var raw =
                StrictJsonReader.read(Objects.requireNonNull(canonicalManifest, "canonicalManifest"), MAX_MANIFEST_BYTES);
        Map<String, Object> declaration = new TreeMap<>();
        raw
            .root()
            .members()
            .forEach((key, value) -> declaration.put(key, canonical(value)));
        byte[] canonical = ReleaseManifestCodec.encode(declaration).bytes();
        if (!Arrays.equals(canonical, canonicalManifest)) {
            throw invalid();
        }
        if (!new OfflineJsonSchemaValidator()
            .validateOutput(SCHEMA, new String(canonical, StandardCharsets.UTF_8))
            .valid()) {
            throw invalid();
        }
        ReleaseManifest release = ReleaseManifest.read(canonical);
        manifest = canonical.clone();
        Map<String, byte[]> retained = new HashMap<>();
        long total = 0;
        for (Map.Entry<String, byte[]> entry : Objects.requireNonNull(content, "closure").entrySet()) {
            if (retained.size() == MAX_CLOSURE_ENTRIES) {
                throw invalid();
            }
            String ref = WireScalars.digest(entry.getKey(), "contentRef");
            byte[] bytes = Objects.requireNonNull(entry.getValue(), "content bytes");
            if (!ownsContent) {
                bytes = bytes.clone();
            }
            total = Math.addExact(total, bytes.length);
            if (total > MAX_RETAINED_BYTES || !ref.equals(digest(bytes)) || retained.putIfAbsent(ref, bytes) != null) {
                throw invalid();
            }
        }
        JsonNode tree = JSON.readTree(manifest);
        Validator validator = new Validator(tree, retained);
        validator.validate();
        validateDeployment(tree, release, deployment, validator);
        if (RefundReleaseValidation.requiresRegistration(deployment) || deployment.executionRegistration().isPresent()) {
            var registration = deployment.executionRegistration().orElseThrow(PublishedRelease::invalid);
            registration.validateRelease(release);
            registration.validateDeployment(deployment);
        }
        closure = Map.copyOf(retained);
        releaseRef = digest(manifest);
        binding = new DurableAgentBindingDigest(DurableAgentBindingIdentity.create(deployment).digest());
    }

    /**
     * Validates the canonical manifest and schema, referenced Blob digests and lengths, declared references and
     * implementation class entries, platform constraints, actual model and Tool identities, and supported Tool
     * execution and recovery bindings. Fixed first-party refund adapters additionally require their complete actual
     * CodeSource artifact, fixed JSON input/output schemas and SQL template.
     *
     * <p>This does not establish declared ABI compatibility, arbitrary adapter or policy semantics, equivalence of
     * the complete ordered runtime classpath, or runtime compatibility qualification. The trusted Host publisher
     * remains responsible for those facts; user request metadata cannot create publications.</p>
     * @param canonicalManifest canonical UTF-8 bytes of the release manifest
     * @param closure digest to original referenced bytes, including classpath JARs and contract documents
     * @param deployment actual existing immutable runtime binding registered by the Host
     * @return immutable retained publication
     */
    public static PublishedRelease of(byte[] canonicalManifest, Map<String, byte[]> closure,
            DurableAgentDeployment deployment) {
        return new PublishedRelease(canonicalManifest, closure, deployment, false);
    }

    /**
     * Validates a prepared release against the installed deployment. The prepared release supplies
     * a private copy of its retained bytes for this publication.
     * @param prepared exact prepared manifest and content
     * @param deployment installed Host binding
     * @return immutable retained publication
     */
    public static PublishedRelease of(PreparedRelease prepared, DurableAgentDeployment deployment) {
        Objects.requireNonNull(prepared, "prepared");
        return new PublishedRelease(prepared.manifest().bytes(), prepared.closure(), deployment, true);
    }

    /**
     * @return digest of the formal canonical manifest, never the runtime binding digest
     */
    public String releaseRef() {
        return releaseRef;
    }

    /**
     * @return defensive copy of exact canonical publication bytes
     */
    public byte[] manifest() {
        return manifest.clone();
    }

    /**
     * Returns the original validated semantic deployment identity for exact Host composition.
     * This read grants no authorization or qualification and never registers an unknown deployment.
     * @return the retained binding digest, distinct from this Release manifest digest
     */
    public DurableAgentBindingDigest binding() {
        return binding;
    }

    DurableAgentDeployment deployment() {
        return deployment;
    }

    /**
     * Trusted composition only; callers cannot mutate the validated publication.
     */
    Map<String, byte[]> retainedContent() {
        Map<String, byte[]> copy = new HashMap<>();
        closure.forEach((ref, bytes) -> copy.put(ref, bytes.clone()));
        return Map.copyOf(copy);
    }

    byte[] retainedMaterial(String digest) {
        byte[] bytes=closure.get(WireScalars.digest(digest,"materialRef"));
        if(bytes==null) throw invalid();
        return bytes.clone();
    }

    @Override
    public String toString() {
        return "PublishedRelease[redacted]";
    }

    private static Object canonical(RawJsonValue value) {
        if (value instanceof RawJsonValue.StringValue text) {
            return text.value();
        }
        if (value instanceof RawJsonValue.BooleanValue bool) {
            return bool.value();
        }
        if (value instanceof RawJsonValue.ArrayValue array) {
            return array.elements().stream().map(PublishedRelease::canonical).toList();
        }
        if (value instanceof RawJsonValue.ObjectValue object) {
            Map<String, Object> result = new TreeMap<>();
            object
                .members()
                .forEach((key, member) -> result.put(key, canonical(member)));
            return result;
        }
        // formal manifests have no numeric or null JSON values
        throw invalid();
    }

    private static JsonOutputSchema schema() {
        try (var input = PublishedRelease.class.getResourceAsStream("release-manifest.schema.json")) {
            if (input == null) {
                throw new IllegalStateException("Publication schema unavailable");
            }
            return JsonOutputSchema.of("release_manifest", new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalStateException("Publication schema unavailable");
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid or incomplete Release publication");
    }

    private static void validateDeployment(JsonNode root, ReleaseManifest release, DurableAgentDeployment deployment,
            Validator validator) {
        List<String> models = new ArrayList<>();
        root
            .get("modelBindings")
            .properties()
            .forEach(entry -> models.add(entry.getValue().get("modelId").asString()));
        List<String> actualModels = deployment
            .models()
            .stream()
            .map(v -> v.model().modelId())
            .sorted()
            .toList();
        if (!models.stream().sorted().toList().equals(actualModels)) {
            throw invalid();
        }
        Set<String> tools = new HashSet<>();
        root
            .get("toolBindings")
            .properties()
            .forEach(entry -> tools.add(entry.getKey()));
        if (!tools.equals(new HashSet<>(deployment
            .tools()
            .stream()
            .map(v -> v.toolName())
            .toList()))) {
            throw invalid();
        }
        for (var actual : deployment.tools()) {
            JsonNode declared = root.get("toolBindings").get(actual.toolName());
            switch (declared.get("kind").asString()) {
                case "READ_TOOL" -> {
                    if (!"READ_ONLY".equals(actual.tool().tool().effectKind().name())) {
                        throw invalid();
                    }
                    validateReadRecovery(declared.get("recovery"), actual.recoveryPlan());
                }
                case "WORKSPACE_MUTATION", "WORKSPACE_COMMAND" -> validateWorkspacePublication(release, deployment);
                case "BUSINESS_QUERYABLE_WRITE" -> {
                    var bridge = io.github.ohyusu.longo.durable.postgres.ManagedBusinessBinding.require(actual);
                    var spec = actual.tool().tool().spec();
                    if (!(spec.inputContract() instanceof io.github.ohyusu.longo.api.tool.ToolInputContract.JsonSchema input)
                            || spec.outputJsonSchema().isEmpty()
                            || input.dialect() != io.github.ohyusu.longo.api.schema.JsonSchemaDialect.DRAFT_2020_12
                            || spec.outputSchemaDialect() != io.github.ohyusu.longo.api.schema.JsonSchemaDialect.DRAFT_2020_12)
                        throw invalid();
                    validator.fixedSchema(declared.get("inputSchema"), input.schema().getBytes(StandardCharsets.UTF_8));
                    validator.fixedSchema(declared.get("outputSchema"), spec.outputJsonSchema().orElseThrow().getBytes(StandardCharsets.UTF_8));
                    validator.knownImplementation(declared.get("implementation"), bridge.adapterType());
                    validator.knownImplementation(declared.get("prepareImplementation"), bridge.adapterType());
                    validator.knownImplementation(declared.get("queryImplementation"), bridge.adapterType());
                    var registration = deployment.executionRegistration().orElseThrow(PublishedRelease::invalid);
                    registration.validateRelease(release); registration.validateDeployment(deployment);
                    JsonNode resource = root.get("resourceContracts").get(declared.get("resourceSlot").asString());
                    String credential = declared.get("credentialSlot").asString();
                    if (!"BUSINESS_RECEIPT_TARGET_V1".equals(resource.path("kind").asString())
                            || !credential.equals(resource.path("credentialSlot").asString())) throw invalid();
                    Set<String> actions = new HashSet<>();
                    root.get("credentialSlots").get(credential).get("requiredActions").forEach(value -> actions.add(value.asString()));
                    if (!actions.equals(Set.of("TARGET_EXECUTE", "TARGET_RECONCILE"))) throw invalid();
                    for (String required : List.of("cfa.submit-request/1", "cfa.respond-request/1",
                            "cfa.durable-materialization-observation/1", "cfa.durable-effective-conversation/1",
                            "cfa.durable-provider-options/1",
                            io.github.ohyusu.longo.durable.postgres.PostgresManagedBusinessRuntime.INPUT_SCHEMA)) {
                        var matches = new ArrayList<JsonNode>();
                        root.get("codecs").properties().forEach(entry -> {
                            if (required.equals(entry.getValue().path("schemaId").asString())) matches.add(entry.getValue());
                        });
                        if (matches.size() != 1 || !"1".equals(matches.get(0).path("schemaRevision").asString())
                                || !"EXACT_BYTES".equals(matches.get(0).path("encoding").asString())) throw invalid();
                    }
                }
                case "PG_REFUND_EXACT" -> RefundReleaseValidation.validate(root, declared, actual,
                        validator::fixedSchema, validator::knownImplementation);
                default -> throw invalid();
            }
        }
    }

    /**
     * Workspace declarations require the exact registered slot/domain and actual WRITE/RECONCILE bindings.
     * Reconciliation observes the original attempt; this confers no target transaction or permanent receipt guarantee.
     */
    static void validateWorkspacePublication(ReleaseManifest release, DurableAgentDeployment deployment) {
        if (release.toolBindings().values().stream().noneMatch(WorkspaceToolBinding.class::isInstance)) {
            throw invalid();
        }
        var registration = deployment.executionRegistration().orElseThrow(PublishedRelease::invalid);
        registration.validateRelease(release);
        registration.validateDeployment(deployment);
    }

    /**
     * Exact declared read observation retry contract; this grants no write recovery authority.
     */
    static void validateReadRecovery(JsonNode declared, EffectRecoveryPlan actual) {
        if (!"RETRY_READ_OBSERVATION".equals(declared.path("kind").asString())
                || !"NEW_OBSERVATION_RETAIN_ADOPTED_BYTES".equals(declared.path("replaySemantics").asString())) {
            throw invalid();
        }
        long attempts = WireScalars.parsePositiveCount(declared.path("maxAttempts").asString(), "maxAttempts");
        EffectRecoveryPlan.Mode expected =
                attempts == 1 ? EffectRecoveryPlan.Mode.MANUAL : EffectRecoveryPlan.Mode.RETRY;
        if (actual.mode() != expected || attempts != actual.maxAttempts()) {
            throw invalid();
        }
    }

    private static final class Validator {
        private final JsonNode root;
        private final Map<String, byte[]> bytes;
        private final Map<String, String> artifacts = new HashMap<>();
        private final Map<String, Set<String>> entries = new HashMap<>();
        private final Set<String> referenced = new HashSet<>();
        private final Map<Path, Set<String>> verifiedCodeSources = new HashMap<>();

        private Validator(JsonNode root, Map<String, byte[]> bytes) {
            this.root = root;
            this.bytes = bytes;
        }

        private void validate() {
            for (JsonNode artifact : root.get("executionArtifacts").get("classpath")) {
                artifact(artifact);
            }
            JsonNode platform = root.get("executionArtifacts").get("platform");
            for (JsonNode artifact : platform.get("nativeLibraries")) {
                artifact(artifact);
            }
            long feature = positive(platform.get("javaFeature").asString());
            if (feature < 21 || Runtime.version().feature() < feature) {
                throw invalid();
            }
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            String osFamily = os.contains("mac")
                    ? "MACOS"
                    : os.contains("win") ? "WINDOWS" : os.contains("linux") ? "LINUX" : "UNSUPPORTED";
            String arch = System.getProperty("os.arch", "");
            String architecture = arch.equals("aarch64") || arch.equals("arm64")
                    ? "AARCH64"
                    : arch.equals("amd64") || arch.equals("x86_64") ? "X86_64" : "UNSUPPORTED";
            if (!osFamily.equals(platform.get("osFamily").asString())
                    || !architecture.equals(platform.get("architecture").asString())) {
                throw invalid();
            }
            walk(root, "");
            if (!referenced.equals(bytes.keySet())) {
                throw invalid();
            }
        }

        private void artifact(JsonNode artifact) {
            String id = artifact.get("artifactId").asString();
            if (artifacts.putIfAbsent(id, artifact.get("content").get("digest").asString()) != null) {
                throw invalid();
            }
        }

        private void walk(JsonNode node, String field) {
            if (node.isObject()) {
                if (node.has("digest") && node.has("byteLength") && node.has("mediaType")) {
                    blob(node);
                }
                if (node.has("artifactId") && node.has("entrypoint") && node.has("abi")) {
                    implementation(node);
                }
                if (node.has("schemaId") && node.has("schemaRevision") && node.has("codecId") && node.has("content")) {
                    JsonNode codec = root.get("codecs").get(node.get("codecId").asString());
                    if (codec == null || !codec.get("schemaId").equals(node.get("schemaId"))
                            || !codec.get("schemaRevision").equals(node.get("schemaRevision"))) {
                        throw invalid();
                    }
                }
                for (var entry : node.properties()) {
                    walk(entry.getValue(), entry.getKey());
                }
            } else if (node.isArray()) {
                String previous = null;
                for (JsonNode item : node) {
                    if (SET_ARRAYS.contains(field)) {
                        String current = item.asString();
                        if (previous != null && previous.compareTo(current) >= 0) {
                            throw invalid();
                        }
                        previous = current;
                        if (field.equals("requiredCodecIds") && !root.get("codecs").has(current)) {
                            throw invalid();
                        }
                        if (field.equals("dependencyArtifactIds") && !artifacts.containsKey(current)) {
                            throw invalid();
                        }
                        if (field.equals("visibleToolBindingIds") && !root.get("toolBindings").has(current)) {
                            throw invalid();
                        }
                    }
                    walk(item, field);
                }
            } else if (node.isString()) {
                String value = node.asString();
                if (COUNTS.contains(field)) {
                    long count = count(value);
                    if (!field.equals("byteLength") && count < 1) {
                        throw invalid();
                    }
                }
                if (field.equals("credentialSlot") && !root.get("credentialSlots").has(value)) {
                    throw invalid();
                }
                if (field.equals("resourceSlot") && !root.get("resourceContracts").has(value)) {
                    throw invalid();
                }
            }
        }

        private void blob(JsonNode blob) {
            String digest = blob.get("digest").asString();
            byte[] original = bytes.get(digest);
            if (original == null || original.length != count(blob.get("byteLength").asString())) {
                throw invalid();
            }
            referenced.add(digest);
        }

        private void implementation(JsonNode implementation) {
            String ref = artifacts.get(implementation.get("artifactId").asString());
            if (ref == null) {
                throw invalid();
            }
            String entrypoint = implementation.get("entrypoint").asString();
            int member = entrypoint.indexOf('#');
            String binaryName = member < 0 ? entrypoint : entrypoint.substring(0, member);
            if (!binaryName.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
                throw invalid();
            }
            Set<String> archive = entries.computeIfAbsent(ref, this::archive);
            if (!archive.contains(binaryName.replace('.', '/') + ".class")) {
                throw invalid();
            }
        }

        private void fixedSchema(JsonNode declaration, byte[] expected) {
            byte[] retained = bytes.get(declaration.get("content").get("digest").asString());
            if (!Arrays.equals(expected, retained)) {
                throw invalid();
            }
        }

        private void knownImplementation(JsonNode declaration, Class<?> actual) {
            if (!actual.getName().equals(declaration.get("entrypoint").asString())) {
                throw invalid();
            }
            String entryName = actual.getName().replace('.', '/') + ".class";
            String artifactRef = artifacts.get(declaration.get("artifactId").asString());
            byte[] archive = bytes.get(artifactRef);
            verifyWholeCodeSource(actual, artifactRef, archive);
            try (var expected = actual.getResourceAsStream("/" + entryName);
                    var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
                if (expected == null) {
                    throw invalid();
                }
                byte[] liveClass = expected.readNBytes(1_048_577);
                if (liveClass.length > 1_048_576) {
                    throw invalid();
                }
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (entryName.equals(entry.getName())) {
                        if (!Arrays.equals(liveClass, zip.readNBytes(liveClass.length + 1))) {
                            throw invalid();
                        }
                        return;
                    }
                }
            } catch (IOException failure) {
                throw invalid();
            }
            throw invalid();
        }

        /**
         * Fixed strong adapters must retain their complete actual artifact, including unnamed helpers.
         */
        private void verifyWholeCodeSource(Class<?> actual, String ref, byte[] retained) {
            try {
                var codeSource = actual.getProtectionDomain().getCodeSource();
                if (codeSource == null || !"file".equals(codeSource.getLocation().getProtocol())) {
                    throw invalid();
                }
                Path source = Path.of(codeSource.getLocation().toURI()).toRealPath();
                Set<String> verified = verifiedCodeSources.computeIfAbsent(source, ignored -> new HashSet<>());
                if (verified.contains(ref)) {
                    return;
                }
                if (Files.isRegularFile(source)) {
                    if (Files.size(source) != retained.length || retained.length > MAX_RETAINED_BYTES) {
                        throw invalid();
                    }
                    try (var input = Files.newInputStream(source)) {
                        byte[] block = new byte[8192];
                        int offset = 0;
                        for (int n; (n = input.read(block)) != -1; ) {
                            if (offset > retained.length - n
                                    || !Arrays.equals(block, 0, n, retained, offset, offset + n)) {
                                throw invalid();
                            }
                            offset += n;
                        }
                        if (offset != retained.length) {
                            throw invalid();
                        }
                    }
                } else if (Files.isDirectory(source)) {
                    Map<String, Path> remaining = new HashMap<>();
                    try (var walk = Files.walk(source, FileVisitOption.FOLLOW_LINKS)) {
                        var paths = walk.iterator();
                        while (paths.hasNext()) {
                            Path path = paths.next();
                            if (Files.isDirectory(path)) {
                                continue;
                            }
                            if (!Files.isRegularFile(path) || remaining.size() >= 100_000) {
                                throw invalid();
                            }
                            String name = source.relativize(path).toString().replace(File.separatorChar, '/');
                            if (remaining.putIfAbsent(name, path) != null) {
                                throw invalid();
                            }
                        }
                    }
                    long decoded = 0;
                    try (var zip = new ZipInputStream(new ByteArrayInputStream(retained))) {
                        byte[] archived = new byte[8192], observed = new byte[8192];
                        for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                            if (entry.isDirectory()) {
                                continue;
                            }
                            Path path = remaining.remove(entry.getName());
                            if (path == null) {
                                throw invalid();
                            }
                            try (var input = Files.newInputStream(path)) {
                                for (int n; (n = zip.read(archived)) != -1; ) {
                                    decoded += n;
                                    if (decoded > MAX_RETAINED_BYTES || input.readNBytes(observed, 0, n) != n
                                            || !Arrays.equals(archived, 0, n, observed, 0, n)) {
                                        throw invalid();
                                    }
                                }
                                if (input.read() != -1) {
                                    throw invalid();
                                }
                            }
                        }
                    }
                    if (!remaining.isEmpty()) {
                        throw invalid();
                    }
                } else {
                    throw invalid();
                }
                verified.add(ref);
            } catch (IOException | URISyntaxException | SecurityException failure) {
                throw invalid();
            }
        }

        private Set<String> archive(String ref) {
            byte[] original = bytes.get(ref);
            if (original == null) {
                throw invalid();
            }
            Set<String> result = new HashSet<>();
            long decoded = 0;
            try (var zip = new ZipInputStream(new ByteArrayInputStream(original))) {
                byte[] block = new byte[8192];
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (result.size() >= 100_000 || !result.add(entry.getName())) {
                        throw invalid();
                    }
                    for (int n; (n = zip.read(block)) != -1; ) {
                        decoded += n;
                        if (decoded > MAX_RETAINED_BYTES) {
                            throw invalid();
                        }
                    }
                }
            } catch (IOException failure) {
                throw invalid();
            }
            if (result.isEmpty()) {
                throw invalid();
            }
            return result;
        }

        private static long positive(String value) {
            long n = count(value);
            if (n < 1) {
                throw invalid();
            }
            return n;
        }

        private static long count(String value) {
            if (!value.matches("0|[1-9][0-9]*")) {
                throw invalid();
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException failure) {
                throw invalid();
            }
        }
    }
}
