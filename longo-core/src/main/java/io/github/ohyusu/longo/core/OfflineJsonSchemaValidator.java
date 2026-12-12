package io.github.ohyusu.longo.core;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.util.ArrayList;
import java.util.Optional;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import com.networknt.schema.Error;
import tools.jackson.databind.DeserializationFeature;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.dialect.Dialects;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Offline, fail-fast Draft 2020-12 validation at both model and tool trust
 * boundaries. Schemas are trusted application artifacts; generated JSON is
 * always treated as untrusted input.
 */
public final class OfflineJsonSchemaValidator {
    private static final int MAX_CACHED_SCHEMAS = 1_024;
    private static final int MAX_REPORTED_ERRORS = 3;
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(64)
            .maxDocumentLength(4_194_304)
            .maxTokenCount(1_000_000)
            .maxNumberLength(256)
            .maxStringLength(4_194_304)
            .maxNameLength(8_192)
            .build())
        .build();
    // Never send a raw JSON string to the evaluator's default binary-float parser.
    // The same exact representation is required on both sides of every comparison.
    private static final JsonMapper EXACT_JSON = JsonMapper.builder(JSON)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private final SchemaRegistry registry;
    private final Schema metaSchema;
    private final Map<String, Schema> schemas = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Schema> eldest) {
            return size() > MAX_CACHED_SCHEMAS;
        }
    };

    /**
     * Creates an offline validator with a bounded compiled-schema cache.
     */
    public OfflineJsonSchemaValidator() {
        SchemaRegistryConfig config = SchemaRegistryConfig
            .builder()
            .failFast(false)
            .formatAssertionsEnabled(false)
            .preloadSchema(true)
            .typeLoose(false)
            .build();
        this.registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12, builder -> builder
            .schemaRegistryConfig(config)
            .schemaLoader(loader -> loader.fetchRemoteResources(false)));
        var draft202012 = Dialects.getDraft202012();
        SchemaRegistry metaRegistry = SchemaRegistry.withDialect(draft202012, builder -> builder
            .schemaRegistryConfig(config)
            .schemaLoader(loader -> loader.fetchRemoteResources(false)));
        this.metaSchema = metaRegistry.getSchema(SchemaLocation.of(draft202012.getId()));
    }

    /**
     * Compiles and validates one Tool's declared schemas before execution.
     *
     * @param tool authoritative tool contract
     */
    public void validateToolSchema(ToolSpec tool) {
        Objects.requireNonNull(tool, "tool");
        if (tool.inputContract() instanceof ToolInputContract.JsonSchema input) {
            schema(input.schema(), input.dialect(), "tool '" + tool.name() + "' input");
        }
        tool
            .outputJsonSchema()
            .ifPresent(output -> schema(output, tool.outputSchemaDialect(), "tool '" + tool.name() + "' output"));
    }

    /**
     * Validates one untrusted model-produced Tool argument document.
     *
     * @param tool authoritative tool contract
     * @param input lossless untrusted Provider input
     * @return closed validation result with a bounded explanation
     */
    public Validation validateToolArguments(ToolSpec tool, ToolInput input) {
        Objects.requireNonNull(tool, "tool");
        Objects.requireNonNull(input, "input");
        if (tool.inputContract() instanceof ToolInputContract.JsonSchema contract) {
            if (!(input instanceof ToolInput.Json json)) {
                return Validation.rejected("Tool input kind does not match the declared JSON contract");
            }
            return validate(contract.schema(), contract.dialect(), json.raw(), "tool '" + tool.name() + "'",
                    "Tool arguments");
        }
        if (!(input instanceof ToolInput.FreeForm)) {
            return Validation.rejected("Tool input kind does not match the declared free-form contract");
        }
        // The Provider is responsible for enforcing any advertised grammar.
        // The Kernel proves the frozen contract/value kind match and preserves
        // the exact text; it does not grow a second grammar implementation.
        return Validation.accepted();
    }

    /**
     * Validates one successful Tool result against its output contract.
     *
     * @param tool authoritative tool contract
     * @param structuredJson structured result, if returned by the handler
     * @return closed validation result with a bounded explanation
     */
    public Validation validateToolResult(ToolSpec tool, Optional<String> structuredJson) {
        Objects.requireNonNull(tool, "tool");
        Objects.requireNonNull(structuredJson, "structuredJson");
        if (structuredJson.isPresent()) {
            try {
                StrictJsonReader.validateValue(structuredJson.orElseThrow(), StrictJsonReader.MAX_SUPPORTED_BYTES);
            } catch (WireDecodeException invalid) {
                return Validation.rejected("Tool result violates the strict JSON syntax contract: " + invalid.reason());
            }
        }
        if (tool.outputJsonSchema().isEmpty()) {
            return Validation.accepted();
        }
        if (structuredJson.isEmpty()) {
            return Validation.rejected("Tool did not return the structured JSON required by its " + "output schema");
        }
        // Syntax acceptance and the resources supported by this schema evaluator
        // are distinct. No-schema results never enter this narrower evaluator.
        try {
            requireBoundedJson(structuredJson.orElseThrow(), "Tool result");
        } catch (StreamConstraintsException excessive) {
            return Validation.rejected("Tool result exceeds the JSON Schema evaluation limits");
        } catch (RuntimeException unavailable) {
            return Validation.rejected("Tool result could not be read by the JSON Schema evaluator");
        }
        return validateSchema(tool.outputJsonSchema().orElseThrow(), tool.outputSchemaDialect(),
                structuredJson.orElseThrow(), "tool '" + tool.name() + "' output", "Tool result");
    }

    /**
     * Compiles and validates one declared final-output schema.
     *
     * @param output authoritative final-output contract
     */
    public void validateOutputSchema(JsonOutputSchema output) {
        Objects.requireNonNull(output, "output");
        schema(output.schema(), output.dialect(), "output '" + output.name() + "'");
    }

    /**
     * Validates one untrusted model-produced final structured output.
     *
     * @param output authoritative final-output contract
     * @param json lossless untrusted provider JSON
     * @return closed validation result with a bounded explanation
     */
    public Validation validateOutput(JsonOutputSchema output, String json) {
        Objects.requireNonNull(output, "output");
        return validate(output.schema(), output.dialect(), json, "output '" + output.name() + "'", "Model output");
    }

    private Validation validate(String schemaText, JsonSchemaDialect dialect, String json, String schemaSubject,
            String valueSubject) {
        Objects.requireNonNull(json, "json");
        try {
            requireBoundedJson(json, valueSubject);
        } catch (RuntimeException malformedJson) {
            return Validation.rejected(
                    valueSubject + " is malformed or incomplete JSON; send one smaller complete JSON document");
        }
        return validateSchema(schemaText, dialect, json, schemaSubject, valueSubject);
    }

    private Validation validateSchema(String schemaText, JsonSchemaDialect dialect, String json, String schemaSubject,
            String valueSubject) {
        try {
            List<Error> errors = schema(schemaText, dialect, schemaSubject).validate(EXACT_JSON.readTree(json));
            if (errors.isEmpty()) {
                return Validation.accepted();
            }
            String rootDetails = rootObjectMismatch(schemaText, json);
            String details = errors
                .stream()
                .limit(MAX_REPORTED_ERRORS)
                .map(error -> error.getInstanceLocation() + " [" + error.getKeyword() + "]")
                .reduce((left, right) -> left + ", " + right)
                .orElse("schema mismatch");
            return Validation.rejected(
                    valueSubject + " does not match the declared JSON Schema"
                    + (rootDetails.isEmpty() ? "" : ": " + rootDetails) + "; schema checks: " + details);
        } catch (RuntimeException schemaFailure) {
            return Validation.rejected(valueSubject + " is not valid JSON for the declared schema");
        }
    }

    private static String rootObjectMismatch(String schemaText, String json) {
        try (JsonParser schemaParser = JSON.createParser(ObjectReadContext.empty(), schemaText);
                JsonParser valueParser = JSON.createParser(ObjectReadContext.empty(), json)) {
            JsonNode schema =
                    JsonMapper.builder(JSON).build().readTree(schemaParser);
            JsonNode value =
                    JsonMapper.builder(JSON).build().readTree(valueParser);
            if (schema == null || value == null || !schema.isObject() || !value.isObject()) {
                return "";
            }
            List<String> missing = new ArrayList<>();
            JsonNode required = schema.get("required");
            if (required != null && required.isArray()) {
                required.forEach(item -> {
                    if (item.isString() && !value.has(item.stringValue())) {
                        missing.add(item.stringValue());
                    }
                });
            }
            List<String> unexpected = new ArrayList<>();
            JsonNode properties = schema.get("properties");
            if (schema.path("additionalProperties").isBoolean() && !schema.path("additionalProperties").booleanValue()
                    && properties != null && properties.isObject()) {
                value.propertyNames().forEach(name -> {
                    if (!properties.has(name)) {
                        unexpected.add(name);
                    }
                });
            }
            List<String> facts = new ArrayList<>(2);
            if (!unexpected.isEmpty()) {
                facts.add("unexpected root field(s) " + quoted(unexpected));
            }
            if (!missing.isEmpty()) {
                facts.add("missing required root field(s) " + quoted(missing));
            }
            return String.join("; ", facts);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String quoted(List<String> values) {
        return values
            .stream()
            .limit(8)
            .map(value -> "'" + value + "'")
            .collect(Collectors.joining(", "));
    }

    private static void requireBoundedJson(String json, String subject) {
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), json)) {
            if (parser.nextToken() == null) {
                throw new IllegalArgumentException(subject + " is empty");
            }
            parser.skipChildren();
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException(subject + " contains trailing JSON content");
            }
        }
    }

    private Schema schema(String schemaText, JsonSchemaDialect dialect, String subject) {
        Objects.requireNonNull(schemaText, "schemaText");
        Objects.requireNonNull(dialect, "dialect");
        if (!JsonSchemaDialect.DRAFT_2020_12.equals(dialect)) {
            throw new IllegalArgumentException("Unsupported JSON Schema dialect for " + subject + ": " + dialect.uri());
        }
        requireMatchingDeclaredDialect(schemaText, dialect, subject);
        synchronized (schemas) {
            Schema existing = schemas.get(schemaText);
            if (existing != null) {
                return existing;
            }
            try {
                JsonNode declaration = EXACT_JSON.readTree(schemaText);
                List<Error> schemaErrors = metaSchema.validate(declaration);
                if (!schemaErrors.isEmpty()) {
                    throw new IllegalArgumentException("JSON Schema does not conform to Draft 2020-12");
                }
                Schema compiled = registry.getSchema(declaration);
                // Force lazy keyword/ref initialization before dispatch.
                compiled.initializeValidators();
                schemas.put(schemaText, compiled);
                return compiled;
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid or non-local JSON Schema for " + subject, invalid);
            }
        }
    }

    private static void requireMatchingDeclaredDialect(String schemaText, JsonSchemaDialect dialect, String subject) {
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), schemaText)) {
            JsonToken token = parser.nextToken();
            if (token == JsonToken.START_OBJECT) {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                        throw new IllegalArgumentException("Invalid JSON Schema object for " + subject);
                    }
                    String name = parser.currentName();
                    JsonToken value = parser.nextToken();
                    if ("$schema".equals(name)) {
                        if (value != JsonToken.VALUE_STRING || !dialect.uri().equals(parser.getString())) {
                            throw new IllegalArgumentException(
                                    "JSON Schema $schema does not match the " + "declared dialect for " + subject);
                        }
                    }
                    parser.skipChildren();
                }
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("JSON Schema contains trailing content for " + subject);
            }
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid JSON Schema for " + subject, invalid);
        }
    }

    /**
     * Closed validation result with a bounded, non-sensitive explanation.
     *
     * @param valid whether the value conforms to the declared schema
     * @param explanation bounded rejection reason, or empty when valid
     */
    public record Validation(boolean valid, String explanation) {
        /**
         * Enforces that exactly rejected results carry an explanation.
         *
         * @param valid whether the value conforms to the declared schema
         * @param explanation bounded rejection reason, or empty when valid
         */
        public Validation {
            explanation = Objects.requireNonNull(explanation, "explanation");
            if (valid != explanation.isEmpty()) {
                throw new IllegalArgumentException("Exactly invalid results require an explanation");
            }
        }

        private static Validation accepted() {
            return new Validation(true, "");
        }

        private static Validation rejected(String explanation) {
            // Schema paths and field names may be longer than a terminal diagnostic.
            if (explanation.length() > 2_048) {
                int end = Character.isHighSurrogate(explanation.charAt(2_047)) ? 2_047 : 2_048;
                explanation = explanation.substring(0, end);
            }
            return new Validation(false, explanation);
        }
    }
}
