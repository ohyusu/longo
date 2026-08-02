package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.model.JsonOutputSchema;
import com.alibaba.compileflow.agent.api.schema.JsonSchemaDialect;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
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
import tools.jackson.core.json.JsonFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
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
    private static final String ANY_JSON_SCHEMA = "true";
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(64)
                    .maxDocumentLength(4_194_304)
                    .maxTokenCount(1_000_000)
                    .maxNumberLength(256)
                    .maxStringLength(4_194_304)
                    .maxNameLength(8_192)
                    .build())
            .build();

    private final SchemaRegistry registry;
    private final Schema metaSchema;
    private final Map<String, Schema> schemas = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Schema> eldest) {
            return size() > MAX_CACHED_SCHEMAS;
        }
    };

    /** Creates an offline validator with a bounded compiled-schema cache. */
    public OfflineJsonSchemaValidator() {
        SchemaRegistryConfig config = SchemaRegistryConfig.builder()
                .failFast(false)
                .formatAssertionsEnabled(false)
                .preloadSchema(true)
                .typeLoose(false)
                .build();
        this.registry = SchemaRegistry.withDefaultDialect(
                SpecificationVersion.DRAFT_2020_12,
                builder -> builder
                        .schemaRegistryConfig(config)
                        .schemaLoader(loader ->
                                loader.fetchRemoteResources(false)));
        var draft202012 = Dialects.getDraft202012();
        SchemaRegistry metaRegistry = SchemaRegistry.withDialect(
                draft202012,
                builder -> builder
                        .schemaRegistryConfig(config)
                        .schemaLoader(loader ->
                                loader.fetchRemoteResources(false)));
        this.metaSchema = metaRegistry.getSchema(
                SchemaLocation.of(draft202012.getId()));
    }

    /** Compiles and validates one Tool's declared schemas before execution. */
    public void validateToolSchema(ToolSpec tool) {
        Objects.requireNonNull(tool, "tool");
        schema(
                tool.inputJsonSchema(),
                tool.schemaDialect(),
                "tool '" + tool.name() + "' input");
        tool.outputJsonSchema().ifPresent(output -> schema(
                output,
                tool.schemaDialect(),
                "tool '" + tool.name() + "' output"));
    }

    /** Validates one untrusted model-produced Tool argument document. */
    public Validation validateToolArguments(
            ToolSpec tool, String argumentsJson) {
        Objects.requireNonNull(tool, "tool");
        return validate(
                tool.inputJsonSchema(),
                tool.schemaDialect(),
                argumentsJson,
                "tool '" + tool.name() + "'",
                "Tool arguments");
    }

    /** Validates one successful Tool result against its output contract. */
    public Validation validateToolResult(
            ToolSpec tool, java.util.Optional<String> structuredJson) {
        Objects.requireNonNull(tool, "tool");
        Objects.requireNonNull(structuredJson, "structuredJson");
        if (tool.outputJsonSchema().isEmpty()) {
            return structuredJson.isEmpty()
                    ? Validation.accepted()
                    : validate(
                            ANY_JSON_SCHEMA,
                            tool.schemaDialect(),
                            structuredJson.orElseThrow(),
                            "tool '" + tool.name() + "' JSON syntax",
                            "Tool result");
        }
        if (structuredJson.isEmpty()) {
            return Validation.rejected(
                    "Tool did not return the structured JSON required by its "
                            + "output schema");
        }
        return validate(
                tool.outputJsonSchema().orElseThrow(),
                tool.schemaDialect(),
                structuredJson.orElseThrow(),
                "tool '" + tool.name() + "' output",
                "Tool result");
    }

    /** Compiles and validates one declared final-output schema. */
    public void validateOutputSchema(JsonOutputSchema output) {
        Objects.requireNonNull(output, "output");
        schema(
                output.schema(),
                output.dialect(),
                "output '" + output.name() + "'");
    }

    /** Validates one untrusted model-produced final structured output. */
    public Validation validateOutput(JsonOutputSchema output, String json) {
        Objects.requireNonNull(output, "output");
        return validate(
                output.schema(),
                output.dialect(),
                json,
                "output '" + output.name() + "'",
                "Model output");
    }

    private Validation validate(
            String schemaText,
            JsonSchemaDialect dialect,
            String json,
            String schemaSubject,
            String valueSubject) {
        Objects.requireNonNull(json, "json");
        try {
            requireBoundedJson(json, valueSubject);
            List<Error> errors = schema(
                    schemaText, dialect, schemaSubject).validate(
                    json, InputFormat.JSON);
            if (errors.isEmpty()) {
                return Validation.accepted();
            }
            String details = errors.stream()
                    .limit(MAX_REPORTED_ERRORS)
                    .map(error -> error.getInstanceLocation()
                            + " [" + error.getKeyword() + "]")
                    .reduce((left, right) -> left + ", " + right)
                    .orElse("schema mismatch");
            return Validation.rejected(
                    valueSubject + " does not match the declared JSON Schema: "
                            + details);
        } catch (RuntimeException malformedJson) {
            return Validation.rejected(
                    valueSubject + " is not valid JSON for the declared schema");
        }
    }

    private static void requireBoundedJson(String json, String subject) {
        try (JsonParser parser = JSON.createParser(
                ObjectReadContext.empty(), json)) {
            if (parser.nextToken() == null) {
                throw new IllegalArgumentException(subject + " is empty");
            }
            parser.skipChildren();
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException(
                        subject + " contains trailing JSON content");
            }
        }
    }

    private Schema schema(
            String schemaText,
            JsonSchemaDialect dialect,
            String subject) {
        Objects.requireNonNull(schemaText, "schemaText");
        Objects.requireNonNull(dialect, "dialect");
        if (!JsonSchemaDialect.DRAFT_2020_12.equals(dialect)) {
            throw new IllegalArgumentException(
                    "Unsupported JSON Schema dialect for " + subject + ": "
                            + dialect.uri());
        }
        requireMatchingDeclaredDialect(schemaText, dialect, subject);
        String digest = sha256(dialect.uri() + "\u0000" + schemaText);
        synchronized (schemas) {
            Schema existing = schemas.get(digest);
            if (existing != null) {
                return existing;
            }
            try {
                List<Error> schemaErrors = metaSchema.validate(
                        schemaText, InputFormat.JSON);
                if (!schemaErrors.isEmpty()) {
                    throw new IllegalArgumentException(
                            "JSON Schema does not conform to Draft 2020-12");
                }
                Schema compiled = registry.getSchema(
                        schemaText, InputFormat.JSON);
                // Force lazy keyword/ref initialization before dispatch.
                compiled.initializeValidators();
                schemas.put(digest, compiled);
                return compiled;
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException(
                        "Invalid or non-local JSON Schema for " + subject,
                        invalid);
            }
        }
    }

    private static void requireMatchingDeclaredDialect(
            String schemaText,
            JsonSchemaDialect dialect,
            String subject) {
        try (JsonParser parser = JSON.createParser(
                ObjectReadContext.empty(), schemaText)) {
            JsonToken token = parser.nextToken();
            if (token == JsonToken.START_OBJECT) {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                        throw new IllegalArgumentException(
                                "Invalid JSON Schema object for " + subject);
                    }
                    String name = parser.currentName();
                    JsonToken value = parser.nextToken();
                    if ("$schema".equals(name)) {
                        if (value != JsonToken.VALUE_STRING
                                || !dialect.uri().equals(parser.getString())) {
                            throw new IllegalArgumentException(
                                    "JSON Schema $schema does not match the "
                                            + "declared dialect for " + subject);
                        }
                    }
                    parser.skipChildren();
                }
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException(
                        "JSON Schema contains trailing content for " + subject);
            }
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(
                    "Invalid JSON Schema for " + subject, invalid);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(
                    "SHA-256 is required by Java", impossible);
        }
    }

    /** Closed validation result with a bounded, non-sensitive explanation. */
    public record Validation(boolean valid, String explanation) {

        public Validation {
            explanation = Objects.requireNonNull(explanation, "explanation");
            if (valid != explanation.isEmpty()) {
                throw new IllegalArgumentException(
                        "Exactly invalid results require an explanation");
            }
        }

        private static Validation accepted() {
            return new Validation(true, "");
        }

        private static Validation rejected(String explanation) {
            return new Validation(false, explanation);
        }
    }
}
