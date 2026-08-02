package com.alibaba.compileflow.agent.session.file;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.session.SessionEntry;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Strict versioned JSONL codec without reflective object binding. */
final class SessionJsonCodec {

    private static final String SCHEMA_V1 =
            "compileflow-agent-session-entry/1";
    private static final String SCHEMA_V2 =
            "compileflow-agent-session-entry/2";
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(16)
                    .maxDocumentLength(67_108_864)
                    .maxTokenCount(1_000_000)
                    .maxNumberLength(32)
                    .maxStringLength(4_194_304)
                    .maxNameLength(256)
                    .build())
            .build();

    private SessionJsonCodec() {
    }

    static byte[] encode(
            SessionId sessionId, SessionEntry entry) {
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (JsonGenerator json = JSON.createGenerator(
                    ObjectWriteContext.empty(), output)) {
                json.writeStartObject();
                json.writeStringProperty("schema", SCHEMA_V2);
                json.writeStringProperty("sessionId", sessionId.value());
                json.writeNumberProperty("sequence", entry.sequence());
                json.writeStringProperty("runId", entry.runId().value());
                json.writeStringProperty(
                        "createdAt", entry.createdAt().toString());
                writeStringMap(json, "metadata", entry.metadata());
                json.writeObjectPropertyStart("message");
                AgentMessage message = entry.message();
                json.writeStringProperty("id", message.id().value());
                json.writeStringProperty("role", message.role().name());
                json.writeStringProperty("text", message.text());
                json.writeArrayPropertyStart("toolCalls");
                for (ToolCall call : message.toolCalls()) {
                    json.writeStartObject();
                    json.writeStringProperty("id", call.id().value());
                    json.writeStringProperty("name", call.toolName());
                    json.writeStringProperty(
                            "arguments", call.argumentsJson());
                    json.writeEndObject();
                }
                json.writeEndArray();
                if (message.inResponseTo().isPresent()) {
                    json.writeStringProperty(
                            "inResponseTo",
                            message.inResponseTo().orElseThrow().value());
                } else {
                    json.writeNullProperty("inResponseTo");
                }
                if (message.structuredJson().isPresent()) {
                    json.writeStringProperty(
                            "structuredJson",
                            message.structuredJson().orElseThrow());
                } else {
                    json.writeNullProperty("structuredJson");
                }
                writeStringMap(json, "metadata", message.metadata());
                json.writeEndObject();
                json.writeEndObject();
            }
            output.write('\n');
            return output.toByteArray();
        } catch (RuntimeException failure) {
            throw new FileSessionStoreException(
                    "session.encode-failed",
                    "Could not encode session entry",
                    failure);
        }
    }

    static SessionEntry decode(
            String line, SessionId expectedSessionId) {
        try (JsonParser parser = JSON.createParser(
                ObjectReadContext.empty(), line)) {
            Object value = readValue(parser, parser.nextToken());
            if (parser.nextToken() != null) {
                throw invalid("JSONL entry contains trailing content");
            }
            Map<String, Object> root = object(value, "entry");
            requireOnlyKeys(
                    root,
                    Set.of(
                            "schema", "sessionId", "sequence", "runId",
                            "createdAt", "metadata", "message"),
                    "entry");
            String schema = string(root, "schema");
            if (!SCHEMA_V1.equals(schema) && !SCHEMA_V2.equals(schema)) {
                throw invalid("Unsupported schema");
            }
            String sessionId = string(root, "sessionId");
            if (!expectedSessionId.value().equals(sessionId)) {
                throw invalid("Session ID does not match its storage file");
            }
            long sequence = longNumber(root, "sequence");
            RunId runId = RunId.of(string(root, "runId"));
            Instant createdAt = Instant.parse(string(root, "createdAt"));
            Map<String, String> metadata = stringMap(
                    root.get("metadata"), "metadata");
            Map<String, Object> messageValue = object(
                    root.get("message"), "message");
            requireOnlyKeys(
                    messageValue,
                    SCHEMA_V1.equals(schema)
                            ? Set.of(
                                    "id", "role", "text", "toolCalls",
                                    "inResponseTo", "metadata")
                            : Set.of(
                                    "id", "role", "text", "toolCalls",
                                    "inResponseTo", "structuredJson",
                                    "metadata"),
                    "message");
            MessageId messageId = MessageId.of(
                    string(messageValue, "id"));
            MessageRole role = MessageRole.valueOf(
                    string(messageValue, "role"));
            String text = string(messageValue, "text");
            List<ToolCall> calls = new ArrayList<>();
            for (Object callValue : list(
                    messageValue.get("toolCalls"), "toolCalls")) {
                Map<String, Object> call = object(callValue, "toolCall");
                requireOnlyKeys(
                        call,
                        Set.of("id", "name", "arguments"),
                        "toolCall");
                calls.add(new ToolCall(
                        ToolCallId.of(string(call, "id")),
                        string(call, "name"),
                        string(call, "arguments")));
            }
            requirePresent(messageValue, "inResponseTo");
            Object responseId = messageValue.get("inResponseTo");
            Optional<ToolCallId> inResponseTo = responseId == null
                    ? Optional.empty()
                    : Optional.of(ToolCallId.of(stringValue(
                    responseId, "inResponseTo")));
            if (SCHEMA_V2.equals(schema)) {
                requirePresent(messageValue, "structuredJson");
            }
            Object structuredValue = messageValue.get("structuredJson");
            Optional<String> structuredJson = structuredValue == null
                    ? Optional.empty()
                    : Optional.of(stringValue(
                            structuredValue, "structuredJson"));
            Map<String, String> messageMetadata = stringMap(
                    messageValue.get("metadata"), "message.metadata");
            AgentMessage message = new AgentMessage(
                    messageId,
                    role,
                    text,
                    calls,
                    inResponseTo,
                    structuredJson,
                    messageMetadata);
            return new SessionEntry(
                    sequence, runId, message, createdAt, metadata);
        } catch (FileSessionStoreException known) {
            throw known;
        } catch (RuntimeException failure) {
            throw new FileSessionStoreException(
                    "session.decode-failed",
                    "Invalid session JSONL entry",
                    failure);
        }
    }

    private static Object readValue(
            JsonParser parser, JsonToken token) {
        if (token == null) {
            throw invalid("Empty JSON value");
        }
        return switch (token) {
            case START_OBJECT -> {
                Map<String, Object> values = new LinkedHashMap<>();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                        throw invalid("Expected JSON property name");
                    }
                    String name = parser.currentName();
                    if (values.containsKey(name)) {
                        throw invalid("Duplicate JSON property: " + name);
                    }
                    values.put(name, readValue(parser, parser.nextToken()));
                }
                yield values;
            }
            case START_ARRAY -> {
                List<Object> values = new ArrayList<>();
                JsonToken next;
                while ((next = parser.nextToken()) != JsonToken.END_ARRAY) {
                    values.add(readValue(parser, next));
                }
                yield values;
            }
            case VALUE_STRING -> parser.getString();
            case VALUE_NUMBER_INT -> parser.getNumberValueExact();
            case VALUE_NUMBER_FLOAT -> parser.getDecimalValue();
            case VALUE_TRUE -> true;
            case VALUE_FALSE -> false;
            case VALUE_NULL -> null;
            default -> throw invalid("Unsupported JSON token: " + token);
        };
    }

    private static void writeStringMap(
            JsonGenerator json,
            String name,
            Map<String, String> values) {
        json.writeObjectPropertyStart(name);
        values.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> json.writeStringProperty(
                        entry.getKey(), entry.getValue()));
        json.writeEndObject();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(
            Object value, String name) {
        if (!(value instanceof Map<?, ?> map)
                || map.keySet().stream().anyMatch(key ->
                !(key instanceof String))) {
            throw invalid(name + " must be an object");
        }
        return (Map<String, Object>) map;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value, String name) {
        if (!(value instanceof List<?> values)) {
            throw invalid(name + " must be an array");
        }
        return (List<Object>) values;
    }

    private static String string(
            Map<String, Object> values, String name) {
        if (!values.containsKey(name)) {
            throw invalid("Missing property: " + name);
        }
        return stringValue(values.get(name), name);
    }

    private static void requirePresent(
            Map<String, Object> values, String name) {
        if (!values.containsKey(name)) {
            throw invalid("Missing property: " + name);
        }
    }

    private static String stringValue(Object value, String name) {
        if (!(value instanceof String text)) {
            throw invalid(name + " must be a string");
        }
        return text;
    }

    private static Number number(
            Map<String, Object> values, String name) {
        Object value = values.get(name);
        if (!(value instanceof Number number)) {
            throw invalid(name + " must be a number");
        }
        return number;
    }

    private static long longNumber(
            Map<String, Object> values, String name) {
        Number value = number(values, name);
        try {
            return new java.math.BigDecimal(value.toString()).longValueExact();
        } catch (ArithmeticException invalidNumber) {
            throw invalid(name + " must be an exact 64-bit integer");
        }
    }

    private static void requireString(
            Map<String, Object> values,
            String name,
            String expected) {
        if (!expected.equals(string(values, name))) {
            throw invalid("Unsupported " + name);
        }
    }

    private static void requireOnlyKeys(
            Map<String, Object> values,
            Set<String> allowed,
            String name) {
        values.keySet().stream()
                .filter(key -> !allowed.contains(key))
                .findFirst()
                .ifPresent(key -> {
                    throw invalid(
                            "Unknown " + name + " property: " + key);
                });
    }

    private static Map<String, String> stringMap(
            Object value, String name) {
        Map<String, Object> raw = object(value, name);
        Map<String, String> result = new LinkedHashMap<>();
        raw.forEach((key, mapValue) ->
                result.put(key, stringValue(mapValue, name + "." + key)));
        return Map.copyOf(result);
    }

    private static FileSessionStoreException invalid(String message) {
        return new FileSessionStoreException(
                "session.invalid-jsonl", message);
    }
}
