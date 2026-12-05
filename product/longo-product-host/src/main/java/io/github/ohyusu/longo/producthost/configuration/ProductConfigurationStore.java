package io.github.ohyusu.longo.producthost.configuration;

import java.nio.file.InvalidPathException;
import java.util.Arrays;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.privateDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivate;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Java-authoritative, non-secret Product Provider preference storage.
 *
 * <p>Credentials deliberately remain in each platform's secure store and are
 * never accepted by this boundary.</p>
 */
public final class ProductConfigurationStore {
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_CONFIG_BYTES = 65_536;
    private static final int MAX_MODEL_CHARACTERS = 256;
    private static final Pattern MODEL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]*");
    private static final Set<String> BASE_FIELDS = Set.of("schemaVersion", "provider", "model");
    private static final Set<String> DEEPSEEK_FIELDS =
            Set.of("schemaVersion", "provider", "model", "deepseekReasoningEffort");
    private static final Set<String> OPENAI_COMPATIBLE_FIELDS =
            Set.of("schemaVersion", "provider", "model", "baseUrl", "wireApi");
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(3)
            .maxDocumentLength(MAX_CONFIG_BYTES)
            .maxTokenCount(16)
            .maxNumberLength(4)
            .maxStringLength(2_048)
            .maxNameLength(64)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();
    private final Path configFile;
    private final Path directory;
    private final Set<String> availableProviders;

    public ProductConfigurationStore(Path configFile, Set<String> availableProviders) {
        this.configFile = Objects.requireNonNull(configFile, "configFile").toAbsolutePath().normalize();
        this.directory = Objects.requireNonNull(this.configFile.getParent(), "config parent");
        this.availableProviders = validateAvailableProviders(availableProviders);
    }

    public static ProductConfigurationStore fromEnvironment(Map<String, String> environment) {
        Objects.requireNonNull(environment, "environment");
        return new ProductConfigurationStore(configPath(environment), availableProviders(environment));
    }

    public Optional<ProductConfiguration> read() {
        if (!Files.exists(configFile, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        requirePrivateDirectory();
        try {
            requirePrivateRegularFile(configFile, "Product configuration file");
        } catch (IOException cause) {
            throw failure("Could not inspect Product configuration", cause);
        }
        try {
            long size = Files.size(configFile);
            if (size < 1 || size > MAX_CONFIG_BYTES) {
                throw failure("Product configuration exceeds 64 KiB", null);
            }
            JsonNode root;
            try (InputStream input =
                    Files.newInputStream(configFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                root = MAPPER.readTree(input);
            }
            return Optional.of(parse(root));
        } catch (IOException | RuntimeException cause) {
            if (cause instanceof ProductConfigurationException exact) {
                throw exact;
            }
            throw failure("Could not read Product configuration", cause);
        }
    }

    public ProductConfiguration write(ProductConfiguration candidate) {
        ProductConfiguration configuration = validate(candidate);
        ensurePrivateDirectory();
        try {
            byte[] payload = encode(configuration);
            atomicReplace(configFile, "Product configuration", output -> output.write(payload));
            return configuration;
        } catch (IOException cause) {
            throw failure("Could not publish Product configuration", cause);
        }
    }

    /**
     * Validates a client candidate without reading or publishing configuration.
     */
    public ProductConfiguration validated(ProductConfiguration candidate) {
        return validate(candidate);
    }

    public String json(ProductConfiguration configuration) {
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node(validate(configuration)));
    }

    public Path path() {
        return configFile;
    }

    private ProductConfiguration parse(JsonNode root) {
        if (root == null || !root.isObject() || !root.path("schemaVersion").isInt()
                || root.path("schemaVersion").intValue() != SCHEMA_VERSION || !root.path("provider").isString()
                || !root.path("model").isString()) {
            throw failure("Product configuration failed its closed schema", null);
        }
        String provider = root.path("provider").stringValue();
        Set<String> fields = Set.copyOf(root.propertyNames());
        String effort =
                root.path("deepseekReasoningEffort").isString()
                ? root.path("deepseekReasoningEffort").stringValue()
                : null;
        boolean expectedFields = provider.equals("deepseek")
                ? fields.equals(DEEPSEEK_FIELDS)
                : provider.equals("openai-compatible")
                ? fields.equals(OPENAI_COMPATIBLE_FIELDS)
                : fields.equals(BASE_FIELDS);
        if (!expectedFields) {
            throw failure("Product configuration contains unknown or missing fields", null);
        }
        if (provider.equals("deepseek") && effort == null) {
            throw failure("Persisted DeepSeek reasoning effort must be text", null);
        }
        String baseUrl = root.path("baseUrl").isString() ? root.path("baseUrl").stringValue() : null;
        String wireApi = root.path("wireApi").isString() ? root.path("wireApi").stringValue() : null;
        return validate(
                new ProductConfiguration(SCHEMA_VERSION, provider, root.path("model").stringValue(), effort, baseUrl,
                        wireApi));
    }

    private ProductConfiguration validate(ProductConfiguration candidate) {
        Objects.requireNonNull(candidate, "candidate");
        if (candidate.schemaVersion() != SCHEMA_VERSION) {
            throw failure("Product configuration schemaVersion must be 1", null);
        }
        String provider = bounded(candidate.provider(), "provider", 32).toLowerCase(Locale.ROOT);
        if (!availableProviders.contains(provider)) {
            throw failure("Provider pack is not installed: " + provider, null);
        }
        String model = bounded(candidate.model(), "model", MAX_MODEL_CHARACTERS);
        if (!MODEL_ID.matcher(model).matches()) {
            throw failure("Model must use a portable Product identifier", null);
        }
        if (!provider.equals("openai-compatible")
                && (candidate.baseUrl() != null || candidate.wireApi() != null)) {
            throw failure("Custom endpoint fields require the openai-compatible provider", null);
        }
        String effort = candidate.deepseekReasoningEffort();
        if (provider.equals("deepseek")) {
            String selected = effort == null ? "auto" : bounded(effort, "reasoning effort", 16)
                .toLowerCase(Locale.ROOT);
            if (!Set.of("auto", "off", "low", "high", "max").contains(selected)) {
                throw failure("DeepSeek reasoning effort must be auto, off, low, high or max", null);
            }
            return new ProductConfiguration(SCHEMA_VERSION, provider, model, selected, null, null);
        }
        if (effort != null) {
            throw failure("DeepSeek reasoning effort requires the deepseek provider", null);
        }
        if (provider.equals("openai-compatible")) {
            String baseUrl = compatibleBaseUrl(candidate.baseUrl());
            String wireApi = bounded(candidate.wireApi(), "wire API", 32).toLowerCase(Locale.ROOT);
            if (!wireApi.equals("responses")) {
                throw failure("OpenAI-compatible wire API must be responses", null);
            }
            return new ProductConfiguration(SCHEMA_VERSION, provider, model, null, baseUrl, wireApi);
        }
        return new ProductConfiguration(SCHEMA_VERSION, provider, model, null, null, null);
    }

    private byte[] encode(ProductConfiguration configuration) throws IOException {
        byte[] payload = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(node(configuration));
        if (payload.length < 1 || payload.length > MAX_CONFIG_BYTES) {
            throw failure("Product configuration exceeds 64 KiB", null);
        }
        byte[] withNewline = Arrays.copyOf(payload, payload.length + 1);
        withNewline[withNewline.length - 1] = '\n';
        return withNewline;
    }

    private static ObjectNode node(ProductConfiguration configuration) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", configuration.schemaVersion());
        root.put("provider", configuration.provider());
        root.put("model", configuration.model());
        if (configuration.deepseekReasoningEffort() != null) {
            root.put("deepseekReasoningEffort", configuration.deepseekReasoningEffort());
        }
        if (configuration.baseUrl() != null) {
            root.put("baseUrl", configuration.baseUrl());
            root.put("wireApi", configuration.wireApi());
        }
        return root;
    }

    private static String compatibleBaseUrl(String value) {
        String exact = bounded(value, "Base URL", 2_048);
        URI uri;
        try {
            uri = URI.create(exact);
        } catch (IllegalArgumentException invalid) {
            throw failure("OpenAI-compatible Base URL is invalid", invalid);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw failure("OpenAI-compatible Base URL must be a credential-free HTTPS URL", null);
        }
        String normalized = uri.toString();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private void ensurePrivateDirectory() {
        try {
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(configFile)) {
                throw failure("Product configuration paths must not be symbolic links", null);
            }
            privateDirectory(directory, "Product configuration");
        } catch (IOException cause) {
            throw failure("Could not create private Product configuration directory", cause);
        }
    }

    private void requirePrivateDirectory() {
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw failure("Product configuration parent must be a real directory", null);
        }
        try {
            requirePrivate(directory, "Product configuration directory");
        } catch (IOException cause) {
            throw failure("Could not inspect Product configuration directory", cause);
        }
    }

    private static Path configPath(Map<String, String> environment) {
        String configured = optional(environment.get("LONGO_CONFIG_DIRECTORY"));
        Path target;
        if (configured != null) {
            target = path(configured, "LONGO_CONFIG_DIRECTORY").resolve("config.json");
        } else {
            String xdg = optional(environment.get("XDG_CONFIG_HOME"));
            if (xdg != null) {
                target = path(xdg, "XDG_CONFIG_HOME").resolve("longo").resolve("config.json");
            } else {
                String home = optional(System.getProperty("user.home"));
                if (home == null) {
                    throw failure("user.home is required when no Product config directory is configured", null);
                }
                target = path(home, "user.home").resolve(".config").resolve("longo").resolve("config.json");
            }
        }
        if (!target.isAbsolute()) {
            throw failure("Product configuration directory must be absolute", null);
        }
        return target.toAbsolutePath().normalize();
    }

    private static Set<String> availableProviders(Map<String, String> environment) {
        String configured = optional(environment.get("LONGO_AVAILABLE_PROVIDERS"));
        if (configured == null) {
            return Set.of("deepseek", "openai", "openai-compatible", "zhipu", "anthropic");
        }
        String[] values = configured.split(",", -1);
        LinkedHashSet<String> providers = new LinkedHashSet<>();
        for (String value : values) {
            String provider = value.trim().toLowerCase(Locale.ROOT);
            if (!providers.add(provider)) {
                throw failure("Product Provider manifest contains a duplicate", null);
            }
        }
        return providers;
    }

    private static Set<String> validateAvailableProviders(Set<String> providers) {
        Objects.requireNonNull(providers, "availableProviders");
        if (providers.isEmpty() || providers.size() > 5) {
            throw failure("Product Provider manifest must contain 1-5 providers", null);
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String provider : providers) {
            String exact = bounded(provider, "provider", 32).toLowerCase(Locale.ROOT);
            if (!List.of("deepseek", "openai", "openai-compatible", "zhipu", "anthropic").contains(exact)
                    || !result.add(exact)) {
                throw failure("Product Provider manifest contains an unknown or duplicate provider", null);
            }
        }
        return Set.copyOf(result);
    }

    private static String bounded(String value, String label, int maximum) {
        if (value == null || value.isBlank()) {
            throw failure("Product " + label + " is required", null);
        }
        String exact = value.trim();
        if (exact.length() > maximum || exact.indexOf('\0') >= 0 || exact.indexOf('\r') >= 0 || exact.indexOf('\n') >= 0) {
            throw failure("Product " + label + " exceeds its safe bound", null);
        }
        return exact;
    }

    private static String optional(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Path path(String value, String label) {
        try {
            return Path.of(value);
        } catch (InvalidPathException invalid) {
            throw failure(label + " is invalid", invalid);
        }
    }

    private static ProductConfigurationException failure(String message, Throwable cause) {
        return new ProductConfigurationException(message, cause);
    }

    public record ProductConfiguration(int schemaVersion, String provider, String model, String deepseekReasoningEffort,
            String baseUrl, String wireApi) {}

    public static final class ProductConfigurationException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private ProductConfigurationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
