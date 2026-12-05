package example.research;

import java.net.URI;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Application-owned immutable input. Source URIs are citations, never fetch instructions. */
public final class ResearchSpec {
    public static final String SCHEMA = "cfa.research-agent/v1";
    public static final int MAX_BYTES = 1_048_576;
    static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxDocumentLength(MAX_BYTES)
                    .maxNestingDepth(12).maxStringLength(262_144).maxNameLength(128).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    public record Model(String endpointUri, String endpointAuthorityId, String accountId, String modelId,
            String credentialAuthorityId, String credentialLogicalId) {
        @Override public String toString() { return "Model[redacted]"; }
    }
    public record Source(String title, String uri, String text) {
        @Override public String toString() { return "Source[redacted]"; }
    }

    private final String definitionVersion;
    private final String instructions;
    private final Model model;
    private final long modelResponseWindowMillis;
    private final long toolTimeoutMillis;
    private final Map<String, Source> sources;

    private ResearchSpec(String definitionVersion, String instructions, Model model, long modelWindow,
            long toolWindow, Map<String, Source> sources) {
        this.definitionVersion = definitionVersion;
        this.instructions = instructions;
        this.model = model;
        this.modelResponseWindowMillis = modelWindow;
        this.toolTimeoutMillis = toolWindow;
        this.sources = Collections.unmodifiableMap(new TreeMap<>(sources));
    }

    public static ResearchSpec read(byte[] original) {
        if (original == null || original.length == 0 || original.length > MAX_BYTES) throw invalid();
        JsonNode root = JSON.readTree(original.clone());
        fields(root, Set.of("schema", "definitionVersion", "instructions", "model",
                "modelResponseWindowMillis", "toolTimeoutMillis", "sources"));
        if (!SCHEMA.equals(text(root, "schema", 128))) throw invalid();
        JsonNode m = root.get("model");
        fields(m, Set.of("endpointUri", "endpointAuthorityId", "accountId", "modelId",
                "credentialAuthorityId", "credentialLogicalId"));
        String endpoint = text(m, "endpointUri", 2048);
        URI uri = URI.create(endpoint);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !("https".equals(uri.getScheme())
                || "http".equals(uri.getScheme()) && Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost()))) {
            throw invalid();
        }
        Model model = new Model(endpoint, identifier(m, "endpointAuthorityId"), identifier(m, "accountId"),
                text(m, "modelId", 128), identifier(m, "credentialAuthorityId"), identifier(m, "credentialLogicalId"));
        JsonNode documents = root.get("sources");
        if (documents == null || !documents.isObject() || documents.size() < 1 || documents.size() > 128) throw invalid();
        Map<String, Source> sources = new TreeMap<>();
        for (var entry : documents.properties()) {
            if (!entry.getKey().matches("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}")) throw invalid();
            JsonNode value = entry.getValue();
            fields(value, Set.of("title", "uri", "text"));
            String citation = text(value, "uri", 2048);
            URI address = URI.create(citation);
            if (!Set.of("http", "https").contains(address.getScheme()) || address.getHost() == null
                    || address.getUserInfo() != null) throw invalid();
            sources.put(entry.getKey(), new Source(text(value, "title", 1024), citation, text(value, "text", 262_144)));
        }
        return new ResearchSpec(identifier(root, "definitionVersion"), text(root, "instructions", 65_536), model,
                milliseconds(root, "modelResponseWindowMillis"), milliseconds(root, "toolTimeoutMillis"), sources);
    }

    static void fields(JsonNode value, Set<String> expected) {
        if (value == null || !value.isObject() || !value.propertyNames().equals(expected)) throw invalid();
    }

    static String text(JsonNode value, String field, int maximum) {
        JsonNode child = value.get(field);
        if (child == null || !child.isString() || child.stringValue().isBlank()
                || child.stringValue().length() > maximum || child.stringValue().indexOf('\0') >= 0) throw invalid();
        String result = child.stringValue();
        for (int i = 0; i < result.length(); i++) {
            char c = result.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= result.length() || !Character.isLowSurrogate(result.charAt(i))) throw invalid();
            } else if (Character.isLowSurrogate(c)) throw invalid();
        }
        return result;
    }

    private static String identifier(JsonNode value, String field) {
        String result = text(value, field, 128);
        if (!result.matches("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}")) throw invalid();
        return result;
    }

    private static long milliseconds(JsonNode value, String field) {
        String number = text(value, field, 7);
        if (!number.matches("[1-9][0-9]*")) throw invalid();
        long n = Long.parseLong(number);
        if (n > 3_600_000) throw invalid();
        return n;
    }

    static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid research definition or input"); }
    public String definitionVersion() { return definitionVersion; }
    public String instructions() { return instructions; }
    public Model model() { return model; }
    public long modelResponseWindowMillis() { return modelResponseWindowMillis; }
    public long toolTimeoutMillis() { return toolTimeoutMillis; }
    public Map<String, Source> sources() { return sources; }
    @Override public String toString() { return "ResearchSpec[redacted]"; }
}
