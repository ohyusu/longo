package io.github.ohyusu.longo.producthost.session;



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


/** Exact test executable closure; no production qualification claim. */
final class NativeWorkspacePublication {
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

    NativeWorkspacePublication() throws Exception {
        String configured = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        for (String entry : configured.split(File.pathSeparator)) {
            Path path = Path.of(entry).toRealPath();
            String id = String.format(Locale.ROOT, "classpath-%04d", classpath.size());
            byte[] bytes = Files.isDirectory(path) ? directoryArchive(path) : Files.readAllBytes(path);
            classpath.add(Map.of("artifactId", id, "content", blob(bytes, "application/java-archive")));
            artifactIds.putIfAbsent(path, id);
        }
    }

    void prepare(NativeWorkspaceConsumerTest.Fixture fixture) throws Exception {
        if (Runtime.version().feature() < 21) throw new IllegalStateException("Real runtime requires Java 21+");
        String test = NativeWorkspaceConsumerTest.class.getName();
        String fixtureClass = NativeWorkspaceConsumerTest.Fixture.class.getName();
        var model = new TreeMap<String,Object>();
        model.put("implementation", implementation(NativeWorkspaceConsumerTest.TestModel.class.getName(), "cfa.agent-model.v1"));
        model.put("providerId", "workspace-test-model"); model.put("modelId", "workspace-test-model");
        model.put("selectorAssurance", "MUTABLE_PROVIDER_SELECTOR"); model.put("credentialSlot", "model-fixture");
        model.put("capabilityContract", contract("model-capability",Map.of("toolCalling",true,"streaming",false)));
        model.put("options",contract("model-options",Map.of("responseWindowSeconds","30")));
        model.put("endpointContract",contract("model-endpoint",Map.of("kind","IN_PROCESS_DETERMINISTIC")));
        model.put("recoveryContract",contract("model-recovery",Map.of("kind","MANUAL","automaticAttempts","1")));
        model.put("costPolicy",contract("model-cost",Map.of("kind","NO_EXTERNAL_PROVIDER","cost","0")));
        var tool = new TreeMap<String,Object>();
        tool.put("kind",NativeWorkspaceConsumerTest.commandMode()?"WORKSPACE_COMMAND":"WORKSPACE_MUTATION"); tool.put("contract",contract("workspace-tool-contract",Map.of("operation",NativeWorkspaceConsumerTest.commandMode()?"exact-command":"exact-file-replacement","authority","ORIGINAL_NATIVE_APPROVAL")));
        tool.put("implementation",implementation((NativeWorkspaceConsumerTest.commandMode()?ManagedWorkspaceCommandAdapter.class:ManagedWorkspaceFileAdapter.class).getName(),NativeWorkspaceConsumerTest.commandMode()?"cfa.workspace-command.v1":"cfa.workspace-mutation.v1"));
        tool.put("prepareImplementation",implementation((NativeWorkspaceConsumerTest.commandMode()?ManagedWorkspaceCommandAdapter.class:ManagedWorkspaceFileAdapter.class).getName(),"cfa.workspace-prepare.v1"));
        tool.put("observeImplementation",implementation((NativeWorkspaceConsumerTest.commandMode()?ManagedWorkspaceCommandAdapter.class:ManagedWorkspaceFileAdapter.class).getName(),"cfa.workspace-observe.v1"));
        tool.put("inputSchema",contract("write-input",JSON.readValue(NativeWorkspaceConsumerTest.inputSchema(),Map.class)));
        tool.put("outputSchema",contract("write-output",JSON.readValue(NativeWorkspaceConsumerTest.OUTPUT_SCHEMA,Map.class)));
        tool.put("resourceSlot","workspace");tool.put("effectKind","WRITE");tool.put("recoveryKind","OBSERVE_ORIGINAL_ATTEMPT");
        registerExact("submit-request","cfa.submit-request/1");registerExact("respond-request","cfa.respond-request/1");
        registerExact("step-context","cfa.durable-materialization-observation/1");registerExact("conversation","cfa.durable-effective-conversation/1");
        registerExact("provider-options","cfa.durable-provider-options/1");registerExact("tool-input",NativeWorkspaceConsumerTest.commandMode()?"cfa.workspace-command-input/1":"cfa.workspace-mutation-input/1");
        if(NativeWorkspaceConsumerTest.commandMode()){registerExact("workspace-command-environment","compileflow-agent.workspace-command-environment/v1");registerExact("workspace-command-runner","compileflow-agent.workspace-command-runner/v1");}
        registerExact("session-defaults","cfa.test.workspace-defaults/1");registerExact("runtime-environment","cfa.test.workspace-environment/1");
        var policies = new TreeMap<String,Object>();
        for(String kind:List.of("step","context","approval","finalization"))
            policies.put(kind,Map.of("implementation",implementation(fixtureClass,"cfa.fixture-host.v1"),"configuration",contract("policy-"+kind,Map.of("policy",kind,"approvalWindowMillis","120000"))));
        var definition = contract("definition",Map.of("agentId",fixture.agent.id().value(),"version",fixture.agent.version(),"instructions",fixture.agent.instructions(),"modelId","workspace-test-model","tools",List.of(NativeWorkspaceConsumerTest.toolName())));
        var environment=contract("environment",Map.of("databaseContract","isolated-source-postgresql","workspace","original-real-git-resource","qualificationScope","INTEGRATION_TEST_ONLY"));
        byte[] process;
        try(InputStream source=DurableAgentProcess.class.getClassLoader().getResourceAsStream("META-INF/longo/processes/durable-agent.tbbpm.xml")){process=Objects.requireNonNull(source).readAllBytes();}
        var processDefinition=material("tbbpm",process,"application/xml","EXACT_BYTES","compileflow.tbbpm.xml",canonical(Map.of("syntax","TBBPM_XML","readerContract","compileflow-tbbpm-parser")));
        var runtimeRecovery=contract("runtime-recovery",Map.of("kind","CF_DURABLE_EFFECT_RECEIPTS","process","durable-agent","sessionFrameVersion","3"));
        var resource=Map.of("kind","WORKSPACE_RESOURCE_V1","resolver",implementation(WorkspaceExecutionResources.class.getName(),"cfa.workspace-resource.v1"),"contract",contract("workspace-resource",Map.of("authority","ORIGINAL_CREATE_RESOURCE_PLAN","execution","SAME_TRUSTED_HOST")),"executionDomainRef",NativeWorkspaceConsumerTest.EXECUTION_DOMAIN);
        var credentials=Map.of("model-fixture",Map.of("resolverContract",contract("model-credential",Map.of("kind","IN_PROCESS_NO_SECRET")),"audience","workspace-test-model","requiredActions",List.of("MODEL_INFER")));
        String os=System.getProperty("os.name").toLowerCase(Locale.ROOT);String osFamily=os.contains("mac")?"MACOS":os.contains("linux")?"LINUX":"WINDOWS";
        String arch=System.getProperty("os.arch").toLowerCase(Locale.ROOT);String architecture=arch.equals("aarch64")||arch.equals("arm64")?"AARCH64":"X86_64";
        var manifest=new TreeMap<String,Object>();manifest.put("schema","compileflow-agent.release/v1");manifest.put("definition",definition);
        manifest.put("executionArtifacts",Map.of("kind","JVM_CLASSPATH_LOCK_V1","classpath",classpath,"entrypoint",implementation(test,"cfa.fixture-main.v1"),"platform",Map.of("javaFeature",Integer.toString(Runtime.version().feature()),"osFamily",osFamily,"architecture",architecture,"javaCompatibility","MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME","nativeLibraries",List.of(),"environmentContract",environment)));
        manifest.put("modelBindings",Map.of("workspace-test-model",model));manifest.put("toolBindings",Map.of(NativeWorkspaceConsumerTest.toolName(),tool));manifest.put("policies",policies);
        manifest.put("runtimeContract",Map.of("cfaAbi","cfa.session.v1","cfAbi","cf.durable.v1","processDefinition",processDefinition,"requiredCodecIds",new ArrayList<>(codecs.keySet()),"recoveryContract",runtimeRecovery));
        manifest.put("resourceContracts",Map.of("workspace",resource));manifest.put("credentialSlots",credentials);manifest.put("codecs",new TreeMap<>(codecs));
        this.manifest=ReleaseManifest.read(canonical(manifest));publishedClosure=Map.copyOf(closure);
    }
    String applicationArtifactDigest() throws Exception {
        Path location=Path.of(NativeWorkspaceConsumerTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        String id=artifactIds.get(location);
        return classpath.stream().filter(e->e.get("artifactId").equals(id)).map(e->((String)((Map<?,?>)e.get("content")).get("digest")).substring(7)).findFirst().orElseThrow();
    }
    private void registerExact(String id, String schemaId) throws Exception {
        Map<String, Object> implementation =
                implementation(NativeWorkspacePublication.class.getName(), "cfa.fixture-material-codec.v1");
        codecs.put(id,
                Map.of("schemaId", schemaId, "schemaRevision", "1", "encoding", "EXACT_BYTES", "schemaContent",
                        blob(canonical(Map.of("type", "object")), "application/json"), "reader", implementation,
                        "writer", implementation, "dependencyArtifactIds",
                        artifactIds.values().stream().distinct().sorted().toList()));
    }

    PublishedRelease rebind(NativeWorkspaceConsumerTest.Fixture fixture) {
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
                implementation(NativeWorkspacePublication.class.getName(), "cfa.fixture-material-codec.v1");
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
            return "[" + String.join(",", list.stream().map(NativeWorkspacePublication::canonicalText).toList()) + "]";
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
