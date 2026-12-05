package io.github.ohyusu.longo.code.evidence;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.util.Objects;

/**
 * Strict JSON parsing and serialization shared by the four code tools.
 */
public final class CodeJson {
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(64)
            .maxDocumentLength(4_194_304)
            .maxTokenCount(1_000_000)
            .maxNumberLength(128)
            .maxStringLength(4_194_304)
            .maxNameLength(1_024)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    private CodeJson() {
    }

    public static JsonNode object(String json) {
        try {
            JsonNode node = MAPPER.readTree(Objects.requireNonNull(json, "json"));
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("Tool arguments must be a JSON object");
            }
            return node;
        } catch (JacksonException invalid) {
            throw new IllegalArgumentException("Invalid tool argument JSON", invalid);
        }
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException impossible) {
            throw new IllegalStateException("Could not encode code evidence", impossible);
        }
    }

    public static String requiredText(JsonNode object, String field, int maximumLength) {
        JsonNode value = object.get(field);
        if (value == null || !value.isString() || value.stringValue().isBlank()
                || value.stringValue().length() > maximumLength) {
            throw new IllegalArgumentException(field + " must be non-blank text up to " + maximumLength + " characters");
        }
        return value.stringValue();
    }

    public static int optionalInt(JsonNode object, String field, int defaultValue, int minimum, int maximum) {
        JsonNode value = object.get(field);
        if (value == null) {
            return defaultValue;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        int result = value.intValue();
        if (result < minimum || result > maximum) {
            throw new IllegalArgumentException(field + " must be between " + minimum + " and " + maximum);
        }
        return result;
    }
}
