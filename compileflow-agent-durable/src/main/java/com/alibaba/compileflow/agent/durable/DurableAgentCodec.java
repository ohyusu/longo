package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Strict portable values shared by Durable Provider and loop-state boundaries. */
final class DurableAgentCodec {

    private static final Set<String> MESSAGE_REQUIRED_FIELDS =
            Set.of("id", "role", "text", "toolCalls", "metadata");
    private static final Set<String> TOOL_CALL_FIELDS =
            Set.of("id", "toolName", "argumentsJson", "metadata");
    private static final Set<String> RESPONSE_REQUIRED_FIELDS =
            Set.of("message", "finishReason", "usage", "metadata");
    private static final Set<String> USAGE_FIELDS =
            Set.of(
                    "inputTokens",
                    "outputTokens",
                    "cost",
                    "inputTokensReported",
                    "outputTokensReported",
                    "costReported");

    private DurableAgentCodec() {
    }

    static Map<String, Object> encodeResponse(ModelResponse response) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("message", encodeMessage(response.message()));
        response.providerResponseId().ifPresent(
                id -> value.put("providerResponseId", id));
        value.put("finishReason", response.finishReason());
        value.put("usage", encodeUsage(response.usage()));
        value.put("metadata", response.metadata());
        return Map.copyOf(value);
    }

    static ModelResponse decodeResponse(Object value, String name) {
        Map<String, Object> source = map(value, name);
        requireFields(
                source,
                RESPONSE_REQUIRED_FIELDS,
                Set.of("providerResponseId"),
                name);
        Optional<String> responseId = source.containsKey("providerResponseId")
                ? Optional.of(text(source, "providerResponseId"))
                : Optional.empty();
        return new ModelResponse(
                decodeMessage(source.get("message")),
                responseId,
                text(source, "finishReason"),
                decodeUsage(source.get("usage")),
                stringMap(source.get("metadata"), "metadata"));
    }

    static List<Map<String, Object>> encodeMessages(
            List<AgentMessage> messages) {
        return messages.stream()
                .map(DurableAgentCodec::encodeMessage)
                .toList();
    }

    static List<AgentMessage> decodeMessages(Object value) {
        if (!(value instanceof List<?> values) || values.isEmpty()) {
            throw new IllegalArgumentException(
                    "messages must be a non-empty List");
        }
        return values.stream()
                .map(DurableAgentCodec::decodeMessage)
                .toList();
    }

    static Map<String, Object> encodeUsage(ModelUsage usage) {
        return Map.of(
                "inputTokens", usage.inputTokens(),
                "outputTokens", usage.outputTokens(),
                "cost", usage.cost().toPlainString(),
                "inputTokensReported", usage.inputTokensReported(),
                "outputTokensReported", usage.outputTokensReported(),
                "costReported", usage.costReported());
    }

    static ModelUsage decodeUsage(Object value) {
        Map<String, Object> source = exactMap(value, USAGE_FIELDS, "usage");
        return new ModelUsage(
                longValue(source.get("inputTokens"), "inputTokens"),
                longValue(source.get("outputTokens"), "outputTokens"),
                new BigDecimal(text(source, "cost")),
                bool(source.get("inputTokensReported"), "inputTokensReported"),
                bool(source.get("outputTokensReported"), "outputTokensReported"),
                bool(source.get("costReported"), "costReported"));
    }

    static Map<String, Object> exactMap(
            Object value, Set<String> fields, String name) {
        Map<String, Object> result = map(value, name);
        if (!result.keySet().equals(fields)) {
            throw new IllegalArgumentException(
                    name + " must contain exactly " + fields);
        }
        return result;
    }

    static Map<String, Object> map(Object value, String field) {
        if (!(value instanceof Map<?, ?> source)) {
            throw new IllegalArgumentException(field + " must be a Map");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> {
            if (!(key instanceof String name)) {
                throw new IllegalArgumentException(
                        field + " keys must be Strings");
            }
            if (item == null) {
                throw new IllegalArgumentException(
                        field + " values must not be null");
            }
            result.put(name, item);
        });
        return Map.copyOf(result);
    }

    static String text(Map<String, Object> source, String field) {
        if (!source.containsKey(field)) {
            throw new IllegalArgumentException("Missing field: " + field);
        }
        return requireString(source.get(field), field);
    }

    static long longValue(Object value, String field) {
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException(
                    field + " must be an integer Number");
        }
        if (number instanceof Float || number instanceof Double) {
            throw new IllegalArgumentException(
                    field + " must not be floating point");
        }
        try {
            return new BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException(
                    field + " is outside long range", invalid);
        }
    }

    static int intValue(Object value, String field) {
        long number = longValue(value, field);
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    field + " is outside integer range");
        }
        return (int) number;
    }

    static Map<String, Object> encodeMessage(AgentMessage message) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", message.id().value());
        value.put("role", message.role().name());
        value.put("text", message.text());
        value.put("toolCalls", message.toolCalls().stream()
                .map(DurableAgentCodec::encodeToolCall)
                .toList());
        message.inResponseTo().ifPresent(
                id -> value.put("inResponseTo", id.value()));
        message.structuredJson().ifPresent(
                json -> value.put("structuredJson", json));
        value.put("metadata", message.metadata());
        return Map.copyOf(value);
    }

    static Map<String, Object> encodeToolCall(ToolCall call) {
        return Map.of(
                "id", call.id().value(),
                "toolName", call.toolName(),
                "argumentsJson", call.argumentsJson(),
                "metadata", call.metadata());
    }

    static AgentMessage decodeMessage(Object value) {
        Map<String, Object> source = map(value, "message");
        requireFields(
                source,
                MESSAGE_REQUIRED_FIELDS,
                Set.of("inResponseTo", "structuredJson"),
                "message");
        List<ToolCall> calls = decodeToolCalls(source.get("toolCalls"));
        Optional<ToolCallId> inResponseTo = source.containsKey("inResponseTo")
                ? Optional.of(ToolCallId.of(text(source, "inResponseTo")))
                : Optional.empty();
        Optional<String> structured = source.containsKey("structuredJson")
                ? Optional.of(text(source, "structuredJson"))
                : Optional.empty();
        return new AgentMessage(
                MessageId.of(text(source, "id")),
                MessageRole.valueOf(text(source, "role")),
                text(source, "text"),
                calls,
                inResponseTo,
                structured,
                stringMap(source.get("metadata"), "metadata"));
    }

    private static List<ToolCall> decodeToolCalls(Object value) {
        if (!(value instanceof List<?> values)) {
            throw new IllegalArgumentException("toolCalls must be a List");
        }
        List<ToolCall> result = new ArrayList<>(values.size());
        for (Object item : values) {
            result.add(decodeToolCall(item));
        }
        return List.copyOf(result);
    }

    static ToolCall decodeToolCall(Object value) {
        Map<String, Object> source = exactMap(
                value, TOOL_CALL_FIELDS, "toolCall");
        return new ToolCall(
                ToolCallId.of(text(source, "id")),
                text(source, "toolName"),
                text(source, "argumentsJson"),
                stringMap(source.get("metadata"), "metadata"));
    }

    private static boolean bool(Object value, String field) {
        if (!(value instanceof Boolean flag)) {
            throw new IllegalArgumentException(field + " must be Boolean");
        }
        return flag;
    }

    private static void requireFields(
            Map<String, Object> value,
            Set<String> required,
            Set<String> optional,
            String name) {
        if (!value.keySet().containsAll(required)) {
            throw new IllegalArgumentException(
                    name + " is missing required fields");
        }
        Set<String> allowed = new HashSet<>(required);
        allowed.addAll(optional);
        if (!allowed.containsAll(value.keySet())) {
            throw new IllegalArgumentException(
                    name + " contains unsupported fields");
        }
    }

    static Map<String, String> stringMap(
            Object value, String field) {
        Map<String, Object> source = map(value, field);
        Map<String, String> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(
                key, requireString(item, field + '.' + key)));
        return Map.copyOf(result);
    }

    static String requireString(Object value, String field) {
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(field + " must be a String");
        }
        return text;
    }
}
