package io.github.ohyusu.longo.producthost.session;

import java.util.Locale;
import java.util.Objects;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strict JSON and filesystem codec shared by model-derived Session checkpoints.
 */
final class ProductProjectionCheckpointCodec {
    private static final int MAX_BYTES = 1_048_576;
    private static final Set<String> FIELDS = Set.of("formatVersion", "revision", "sourceMessageCount", "sourceSha256",
            "omittedMessageIds", "summary", "sourceTokens", "projectedTokens");
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(4)
            .maxDocumentLength(MAX_BYTES)
            .maxTokenCount(140_000)
            .maxNumberLength(20)
            .maxStringLength(ProductToolExchangeCheckpointState.MAX_SUMMARY_CHARACTERS)
            .maxNameLength(64)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON).build();

    private ProductProjectionCheckpointCodec() {
    }

    static <T> Optional<T> read(Path path, String label, String errorCode, int maxOmittedMessages,
            AttributesReader attributes, Function<Checkpoint, T> decoder) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            BasicFileAttributes before = attributes.read(path, label);
            if (before.size() > MAX_BYTES) {
                throw failure(errorCode + "-too-large", label + " exceeds its byte limit");
            }
            byte[] bytes;
            try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) {
                throw failure(errorCode + "-too-large", label + " exceeds its byte limit");
            }
            BasicFileAttributes after = attributes.read(path, label);
            if (!sameFile(before, after) || bytes.length != before.size()) {
                throw failure(errorCode + "-changed", label + " changed while being read");
            }
            JsonNode root = MAPPER.readTree(bytes);
            if (root == null || !root.isObject() || root.size() != FIELDS.size() || !propertyNames(root).equals(FIELDS)) {
                throw failure(errorCode + "-invalid", label + " has an invalid shape");
            }
            JsonNode formatVersion = root.get("formatVersion");
            JsonNode revision = root.get("revision");
            JsonNode sourceMessageCount = root.get("sourceMessageCount");
            JsonNode sourceSha256 = root.get("sourceSha256");
            JsonNode omittedMessageIds = root.get("omittedMessageIds");
            JsonNode summary = root.get("summary");
            JsonNode sourceTokens = root.get("sourceTokens");
            JsonNode projectedTokens = root.get("projectedTokens");
            if (!formatVersion.isIntegralNumber() || !formatVersion.canConvertToInt() || !revision.isIntegralNumber()
                    || !revision.canConvertToLong() || !sourceMessageCount.isIntegralNumber()
                    || !sourceMessageCount.canConvertToInt() || !sourceSha256.isString() || !omittedMessageIds.isArray()
                    || !summary.isString() || !sourceTokens.isIntegralNumber() || !sourceTokens.canConvertToLong()
                    || !projectedTokens.isIntegralNumber() || !projectedTokens.canConvertToLong()) {
                throw failure(errorCode + "-invalid", label + " contains invalid values");
            }
            if (omittedMessageIds.size() > maxOmittedMessages) {
                throw failure(errorCode + "-invalid", label + " omits too many messages");
            }
            List<String> ids = new ArrayList<>(omittedMessageIds.size());
            for (JsonNode id : omittedMessageIds) {
                if (!id.isString()) {
                    throw failure(errorCode + "-invalid", label + " message IDs are invalid");
                }
                ids.add(id.stringValue());
            }
            Checkpoint decoded = new Checkpoint(formatVersion.intValue(), revision.longValue(),
                    sourceMessageCount.intValue(), sourceSha256.stringValue(), ids, summary.stringValue(),
                    sourceTokens.longValue(), projectedTokens.longValue());
            return Optional.of(decoder.apply(decoded));
        } catch (JacksonException | IllegalArgumentException invalid) {
            throw failure(errorCode + "-invalid", label + " is not valid strict JSON", invalid);
        } catch (IOException ioFailure) {
            throw failure(errorCode + "-read-failed", "Could not read " + label.toLowerCase(Locale.ROOT),
                    ioFailure);
        }
    }

    static void write(Path path, String label, String errorCode, Checkpoint state) {
        try {
            byte[] bytes = MAPPER.writeValueAsBytes(state.asMap());
            if (bytes.length > MAX_BYTES) {
                throw failure(errorCode + "-too-large", label + " exceeds its byte limit");
            }
            atomicReplace(path, label, output -> output.write(bytes));
        } catch (JacksonException | IOException ioFailure) {
            throw failure(errorCode + "-write-failed", "Could not persist " + label.toLowerCase(Locale.ROOT),
                    ioFailure);
        }
    }

    private static Set<String> propertyNames(JsonNode root) {
        Set<String> names = new HashSet<>();
        root.propertyNames().forEach(names::add);
        return names;
    }

    private static boolean sameFile(BasicFileAttributes before, BasicFileAttributes after) {
        return before.isRegularFile() && after.isRegularFile() && before.size() == after.size()
                && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }

    private static Failure failure(String code, String message) {
        return new Failure(code, message, null);
    }

    private static Failure failure(String code, String message, Throwable cause) {
        return new Failure(code, message, cause);
    }

    record Checkpoint(int formatVersion, long revision, int sourceMessageCount, String sourceSha256,
            List<String> omittedMessageIds, String summary, long sourceTokens, long projectedTokens) {
        Map<String, Object> asMap() {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("formatVersion", formatVersion);
            value.put("revision", revision);
            value.put("sourceMessageCount", sourceMessageCount);
            value.put("sourceSha256", sourceSha256);
            value.put("omittedMessageIds", omittedMessageIds);
            value.put("summary", summary);
            value.put("sourceTokens", sourceTokens);
            value.put("projectedTokens", projectedTokens);
            return value;
        }
    }

    @FunctionalInterface
    interface AttributesReader {
        BasicFileAttributes read(Path path, String label) throws IOException;
    }

    static final class Failure extends IllegalStateException {
        private final String reasonCode;

        private Failure(String reasonCode, String message, Throwable cause) {
            super(message, cause);
            this.reasonCode = reasonCode;
        }

        String reasonCode() {
            return reasonCode;
        }
    }
}
