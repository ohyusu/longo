package io.github.ohyusu.longo.producthost.configuration;

import java.net.URI;
import java.util.Locale;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the bounded, non-secret model snapshot written by the Desktop host.
 */
final class ProductModelCatalogCache {
    private static final System.Logger LOG = System.getLogger(ProductModelCatalogCache.class.getName());
    private static final int MAX_BYTES = 256 * 1_024;
    private static final int MAX_MODELS = 1_024;
    private static final Pattern MODEL_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]{0,255}");
    private static final ObjectMapper JSON = JsonMapper
        .builder(JsonFactory
            .builder()
            .streamReadConstraints(StreamReadConstraints
                .builder()
                .maxNestingDepth(8)
                .maxDocumentLength(MAX_BYTES)
                .maxTokenCount(8_192)
                .maxStringLength(1_024)
                .maxNameLength(64)
                .build())
            .build())
        .build();

    private static String normalizeEndpoint(String value) {
        if (value.isEmpty()) {
            return value;
        }
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Invalid model catalog endpoint");
        }
        String path = uri.normalize().getRawPath();
        if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort()) + path;
    }

    private ProductModelCatalogCache() {
    }

    static List<String> read(Path productStateFile, ProductHostConfiguration.Provider provider, String expectedBaseUrl) {
        Path parent = productStateFile.getParent();
        if (parent == null) {
            return List.of();
        }
        Path cache = parent.resolve("model-catalog.json").toAbsolutePath().normalize();
        if (Files.isSymbolicLink(cache) || !Files.isRegularFile(cache, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try {
            long size = Files.size(cache);
            if (size < 1 || size > MAX_BYTES) {
                return unavailable("size bound");
            }
            JsonNode root;
            try (InputStream input = Files.newInputStream(cache, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                root = JSON.readTree(input);
            }
            JsonNode entry = root == null ? null : root.path("providers").path(provider.id());
            JsonNode models = entry == null ? null : entry.path("models");
            if (root == null || !root.isObject()
                    || (!root.path("schemaVersion").isInt() || root.path("schemaVersion").intValue() != 3)
                    || models == null || !models.isArray() || models.size() > MAX_MODELS) {
                return unavailable("schema or model bound");
            }
            JsonNode baseUrl = entry.path("baseUrl");
            if (!baseUrl.isString()
                    || !normalizeEndpoint(baseUrl.stringValue()).equals(normalizeEndpoint(expectedBaseUrl))) {
                return unavailable("endpoint binding");
            }
            Set<String> unique = new LinkedHashSet<>();
            for (JsonNode model : models) {
                if (!model.isString() || !MODEL_ID.matcher(model.stringValue()).matches()) {
                    return unavailable("model identity");
                }
                unique.add(model.stringValue());
            }
            return List.copyOf(new ArrayList<>(unique));
        } catch (IOException | RuntimeException invalid) {
            return unavailable("unreadable or malformed cache");
        }
    }

    private static List<String> unavailable(String reason) {
        LOG.log(System.Logger.Level.DEBUG, "Desktop model catalog snapshot ignored: {0}", reason);
        return List.of();
    }
}
