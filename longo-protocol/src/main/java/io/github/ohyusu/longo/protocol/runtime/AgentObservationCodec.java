package io.github.ohyusu.longo.protocol.runtime;

import java.util.Locale;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.net.URI;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Strict portable values shared by Durable Provider and loop-state boundaries.
 *
 * @hidden Process-internal serialization infrastructure
 */
public final class AgentObservationCodec {
    private static final Set<String> MESSAGE_REQUIRED_FIELDS = Set.of("id", "role", "content", "toolCalls", "metadata");
    private static final Set<String> TOOL_CALL_FIELDS = Set.of("id", "toolName", "inputKind", "input", "metadata");
    private static final Set<String> CONTINUATION_REQUIRED_FIELDS = Set.of("providerId", "protocol", "payload");
    private static final Set<String> RESPONSE_REQUIRED_FIELDS =
            Set.of("message", "status", "finishReason", "usage", "metadata");
    private static final Set<String> USAGE_FIELDS =
            Set.of("inputTokens", "outputTokens", "cost", "inputTokensReported", "outputTokensReported", "costReported");
    private static final Set<String> TOOL_RESULT_REQUIRED_FIELDS =
            Set.of("outcome", "admission", "disposition", "payload", "errorCode", "admissionCode", "metadata");

    private AgentObservationCodec() {
    }

    public static Map<String, Object> encodeResponse(ModelResponse response) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("message", encodeMessage(response.message()));
        response
            .providerResponseId()
            .ifPresent(id -> value.put("providerResponseId", id));
        value.put("status", response.status().name());
        value.put("finishReason", response.finishReason());
        value.put("usage", encodeUsage(response.usage()));
        value.put("metadata", response.metadata());
        return Map.copyOf(value);
    }

    public static ModelResponse decodeResponse(Object value, String name) {
        Map<String, Object> source = map(value, name);
        requireFields(source, RESPONSE_REQUIRED_FIELDS, Set.of("providerResponseId"), name);
        Optional<String> responseId = source.containsKey("providerResponseId")
                ? Optional.of(text(source, "providerResponseId"))
                : Optional.empty();
        return new ModelResponse(decodeMessage(source.get("message")), responseId,
                ModelResponseStatus.valueOf(text(source, "status")), text(source, "finishReason"),
                decodeUsage(source.get("usage")), stringMap(source.get("metadata"), "metadata"));
    }

    public static List<Map<String, Object>> encodeMessages(List<AgentMessage> messages) {
        return messages.stream().map(AgentObservationCodec::encodeMessage).toList();
    }

    public static List<AgentMessage> decodeMessages(Object value) {
        if (!(value instanceof List<?> values) || values.isEmpty()) {
            throw new IllegalArgumentException("messages must be a non-empty List");
        }
        return values.stream().map(AgentObservationCodec::decodeMessage).toList();
    }

    public static Map<String, Object> encodeUsage(ModelUsage usage) {
        return Map.of("inputTokens", usage.inputTokens(), "outputTokens", usage.outputTokens(), "cost",
                usage.cost().toPlainString(), "inputTokensReported", usage.inputTokensReported(), "outputTokensReported",
                usage.outputTokensReported(), "costReported", usage.costReported());
    }

    public static ModelUsage decodeUsage(Object value) {
        Map<String, Object> source = exactMap(value, USAGE_FIELDS, "usage");
        return new ModelUsage(longValue(source.get("inputTokens"), "inputTokens"),
                longValue(source.get("outputTokens"), "outputTokens"), new BigDecimal(text(source, "cost")),
                bool(source.get("inputTokensReported"), "inputTokensReported"),
                bool(source.get("outputTokensReported"), "outputTokensReported"),
                bool(source.get("costReported"), "costReported"));
    }

    public static Map<String, Object> exactMap(Object value, Set<String> fields, String name) {
        Map<String, Object> result = map(value, name);
        if (!result.keySet().equals(fields)) {
            throw new IllegalArgumentException(name + " must contain exactly " + fields);
        }
        return result;
    }

    public static Map<String, Object> map(Object value, String field) {
        if (!(value instanceof Map<?, ?> source)) {
            throw new IllegalArgumentException(field + " must be a Map");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> {
            if (!(key instanceof String name)) {
                throw new IllegalArgumentException(field + " keys must be Strings");
            }
            if (item == null) {
                throw new IllegalArgumentException(field + " values must not be null");
            }
            result.put(name, item);
        });
        return Map.copyOf(result);
    }

    public static String text(Map<String, Object> source, String field) {
        if (!source.containsKey(field)) {
            throw new IllegalArgumentException("Missing field: " + field);
        }
        return requireString(source.get(field), field);
    }

    public static long longValue(Object value, String field) {
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException(field + " must be an integer Number");
        }
        if (number instanceof Float || number instanceof Double) {
            throw new IllegalArgumentException(field + " must not be floating point");
        }
        try {
            return new BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException(field + " is outside long range", invalid);
        }
    }

    public static int intValue(Object value, String field) {
        long number = longValue(value, field);
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(field + " is outside integer range");
        }
        return (int) number;
    }

    public static Map<String, Object> encodeMessage(AgentMessage message) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", message.id().value());
        value.put("role", message.role().name());
        value.put("content", message.content().stream().map(AgentObservationCodec::encodeMessageContent).toList());
        value.put("toolCalls", message.toolCalls().stream().map(AgentObservationCodec::encodeToolCall).toList());
        message
            .inResponseTo()
            .ifPresent(id -> value.put("inResponseTo", id.value()));
        message
            .toolResultPayload()
            .ifPresent(payload -> value.put("toolResultPayload", encodePayload(payload)));
        message
            .providerContinuation()
            .ifPresent(continuation -> value.put("providerContinuation", encodeContinuation(continuation)));
        message
            .toolResult()
            .ifPresent(fact -> value.put("toolResult", encodeToolResultFact(fact)));
        value.put("metadata", message.metadata());
        return Map.copyOf(value);
    }

    private static Map<String, Object> encodeContinuation(ProviderContinuation continuation) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("providerId", continuation.providerId());
        continuation
            .modelId()
            .ifPresent(model -> value.put("modelId", model));
        value.put("protocol", continuation.protocol());
        value.put("payload", continuation.payload());
        continuation.routeFingerprint().ifPresent(route -> value.put("routeFingerprint", route));
        return Map.copyOf(value);
    }

    public static Map<String, Object> encodeToolCall(ToolCall call) {
        return Map.of("id", call.id().value(), "toolName", call.toolName(), "inputKind",
                call.input() instanceof ToolInput.Json ? "JSON" : "FREE_FORM", "input", call.input().raw(), "metadata",
                call.metadata());
    }

    public static AgentMessage decodeMessage(Object value) {
        Map<String, Object> source = map(value, "message");
        requireFields(source, MESSAGE_REQUIRED_FIELDS,
                Set.of("inResponseTo", "toolResultPayload", "providerContinuation", "toolResult"), "message");
        List<ToolCall> calls = decodeToolCalls(source.get("toolCalls"));
        Optional<ToolCallId> inResponseTo = source.containsKey("inResponseTo")
                ? Optional.of(ToolCallId.of(text(source, "inResponseTo")))
                : Optional.empty();
        MessageRole role = MessageRole.valueOf(text(source, "role"));
        List<MessageContent> content = decodeMessageContentList(source.get("content"));
        Optional<ToolResultPayload> payload = source.containsKey("toolResultPayload")
                ? Optional.of(decodePayload(source.get("toolResultPayload")))
                : Optional.empty();
        Optional<ProviderContinuation> continuation = source.containsKey("providerContinuation")
                ? Optional.of(decodeContinuation(source.get("providerContinuation")))
                : Optional.empty();
        Optional<ToolResultFact> toolResult = source.containsKey("toolResult")
                ? Optional.of(decodeToolResultFact(source.get("toolResult")))
                : Optional.empty();
        AgentMessage.Builder builder = AgentMessage
            .builder(MessageId.of(text(source, "id")), role)
            .content(content)
            .toolCalls(calls)
            .metadata(stringMap(source.get("metadata"), "metadata"));
        inResponseTo.ifPresent(builder::inResponseTo);
        payload.ifPresent(builder::toolResultPayload);
        continuation.ifPresent(builder::providerContinuation);
        toolResult.ifPresent(builder::toolResult);
        return builder.build();
    }

    private static Map<String, Object> encodeToolResultFact(ToolResultFact fact) {
        return Map.of("toolName", fact.toolName(), "outcome", fact.outcome().name(), "admission",
                fact.admission().name(), "disposition", fact.disposition().name(), "errorCode", fact.errorCode(),
                "admissionCode", fact.admissionCode());
    }

    private static ToolResultFact decodeToolResultFact(Object value) {
        Map<String, Object> source = exactMap(value,
                Set.of("toolName", "outcome", "admission", "disposition", "errorCode", "admissionCode"),
                "toolResultFact");
        return new ToolResultFact(text(source, "toolName"), ToolResult.Outcome.valueOf(text(source, "outcome")),
                ToolResult.ResultAdmission.valueOf(text(source, "admission")),
                ToolResult.Disposition.valueOf(text(source, "disposition")), text(source, "errorCode"),
                text(source, "admissionCode"));
    }

    private static ProviderContinuation decodeContinuation(Object value) {
        Map<String, Object> source = map(value, "providerContinuation");
        requireFields(source, CONTINUATION_REQUIRED_FIELDS, Set.of("modelId", "routeFingerprint"), "providerContinuation");
        return new ProviderContinuation(text(source, "providerId"),
                source.containsKey("modelId") ? Optional.of(text(source, "modelId")) : Optional.empty(),
                text(source, "protocol"), text(source, "payload"),
                source.containsKey("routeFingerprint") ? Optional.of(text(source, "routeFingerprint")) : Optional.empty());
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

    public static ToolCall decodeToolCall(Object value) {
        Map<String, Object> source = map(value, "toolCall");
        if (!source.keySet().equals(TOOL_CALL_FIELDS)) {
            throw new IllegalArgumentException("toolCall contains unsupported fields");
        }
        ToolInput input = switch (text(source, "inputKind")) {
            case "JSON" -> ToolInput.json(text(source, "input"));
            case "FREE_FORM" -> ToolInput.freeForm(text(source, "input"));
            default -> throw new IllegalArgumentException("Unsupported Tool input kind");
        };
        return ToolCall.of(ToolCallId.of(text(source, "id")), text(source, "toolName"), input,
                stringMap(source.get("metadata"), "metadata"));
    }

    public static Map<String, Object> encodeToolResult(ToolResult result) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("outcome", result.outcome().name());
        value.put("admission", result.admission().name());
        value.put("disposition", result.disposition().name());
        value.put("payload", encodePayload(result.payload()));
        value.put("errorCode", result.errorCode());
        value.put("admissionCode", result.admissionCode());
        value.put("metadata", result.metadata());
        return Map.copyOf(value);
    }

    public static ToolResult decodeToolResult(Object value) {
        Map<String, Object> source = map(value, "toolResult");
        requireFields(source, TOOL_RESULT_REQUIRED_FIELDS, Set.of(), "toolResult");
        ToolResultPayload payload = decodePayload(source.get("payload"));
        return ToolResult.restore(ToolResult.Outcome.valueOf(text(source, "outcome")),
                ToolResult.ResultAdmission.valueOf(text(source, "admission")),
                ToolResult.Disposition.valueOf(text(source, "disposition")), payload, text(source, "errorCode"),
                text(source, "admissionCode"), stringMap(source.get("metadata"), "metadata"));
    }

    private static Map<String, Object> encodeMessageContent(MessageContent part) {
        return part instanceof MessageContent.Text text
                ? Map.of("kind", "TEXT", "text", text.value())
                : Map.of("kind", "RESOURCE", "resource", encodeResource(((MessageContent.Resource) part).descriptor()));
    }

    private static List<MessageContent> decodeMessageContentList(Object value) {
        if (!(value instanceof List<?> values)) {
            throw new IllegalArgumentException("content must be a List");
        }
        return values.stream().map(AgentObservationCodec::decodeMessageContent).toList();
    }

    private static MessageContent decodeMessageContent(Object value) {
        Map<String, Object> source = map(value, "content part");
        return switch (text(source, "kind")) {
            case "TEXT" -> {
                requireFields(source, Set.of("kind", "text"), Set.of(), "content part");
                yield MessageContent.text(text(source, "text"));
            }
            case "RESOURCE" -> {
                requireFields(source, Set.of("kind", "resource"), Set.of(), "content part");
                yield MessageContent.resource(decodeResource(source.get("resource")));
            }
            default -> throw new IllegalArgumentException("Unsupported message content kind");
        };
    }

    private static Map<String, Object> encodePayload(ToolResultPayload payload) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("parts",
                payload
                    .parts()
                    .stream()
                    .map(part -> part instanceof ToolResultPayload.Text text
                    ? Map.of("kind", "TEXT", "text", text.value())
                    : Map.of("kind", "RESOURCE", "resource",
                            encodeResource(((ToolResultPayload.Resource) part).descriptor())))
                    .toList());
        payload
            .structuredJson()
            .ifPresent(json -> value.put("structuredJson", json));
        return Map.copyOf(value);
    }

    private static ToolResultPayload decodePayload(Object value) {
        Map<String, Object> source = map(value, "tool result payload");
        requireFields(source, Set.of("parts"), Set.of("structuredJson"), "tool result payload");
        if (!(source.get("parts") instanceof List<?> values)) {
            throw new IllegalArgumentException("Tool result payload parts must be a List");
        }
        List<ToolResultPayload.Part> parts = values.stream().map(item -> {
            Map<String, Object> part = map(item, "tool result part");
            return switch (text(part, "kind")) {
                case "TEXT" -> {
                    requireFields(part, Set.of("kind", "text"), Set.of(), "tool result part");
                    yield (ToolResultPayload.Part) new ToolResultPayload.Text(text(part, "text"));
                }
                case "RESOURCE" -> {
                    requireFields(part, Set.of("kind", "resource"), Set.of(), "tool result part");
                    yield new ToolResultPayload.Resource(decodeResource(part.get("resource")));
                }
                default -> throw new IllegalArgumentException("Unsupported Tool-result content kind");
            };
        }).toList();
        return ToolResultPayload.of(parts,
                source.containsKey("structuredJson") ? Optional.of(text(source, "structuredJson")) : Optional.empty());
    }

    private static Map<String, Object> encodeResource(ResourceDescriptor descriptor) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("kind", descriptor.getClass().getSimpleName().toUpperCase(Locale.ROOT));
        value.put("mediaType", descriptor.mediaType());
        descriptor
            .name()
            .ifPresent(name -> value.put("name", name));
        if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
            value.put("data", Base64.getEncoder().encodeToString(embedded.data()));
        } else if (descriptor instanceof ResourceDescriptor.Reference reference) {
            value.put("uri", reference.uri().toString());
            reference
                .expiresAt()
                .ifPresent(expiry -> value.put("expiresAt", expiry.toString()));
        } else {
            ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) descriptor;
            value.put("providerId", provider.providerId());
            value.put("resourceId", provider.resourceId());
        }
        return Map.copyOf(value);
    }

    private static ResourceDescriptor decodeResource(Object value) {
        Map<String, Object> source = map(value, "resource");
        String mediaType = text(source, "mediaType");
        Optional<String> name = source.containsKey("name") ? Optional.of(text(source, "name")) : Optional.empty();
        return switch (text(source, "kind")) {
            case "EMBEDDED" -> {
                requireFields(source, Set.of("kind", "mediaType", "data"), Set.of("name"), "resource");
                yield ResourceDescriptor.embedded(mediaType, Base64.getDecoder().decode(text(source, "data")), name);
            }
            case "REFERENCE" -> {
                requireFields(source, Set.of("kind", "mediaType", "uri"), Set.of("name", "expiresAt"), "resource");
                yield new ResourceDescriptor.Reference(URI.create(text(source, "uri")), mediaType,
                        source.containsKey("expiresAt") ? Optional.of(Instant.parse(text(source, "expiresAt"))) : Optional.empty(),
                        name);
            }
            case "PROVIDEROWNED" -> {
                requireFields(source, Set.of("kind", "mediaType", "providerId", "resourceId"), Set.of("name"),
                        "resource");
                yield new ResourceDescriptor.ProviderOwned(text(source, "providerId"), text(source, "resourceId"),
                        mediaType, name);
            }
            default -> throw new IllegalArgumentException("Unsupported resource kind");
        };
    }

    private static boolean bool(Object value, String field) {
        if (!(value instanceof Boolean flag)) {
            throw new IllegalArgumentException(field + " must be Boolean");
        }
        return flag;
    }

    private static void requireFields(Map<String, Object> value, Set<String> required, Set<String> optional,
            String name) {
        Set<String> allowed = new HashSet<>(required);
        allowed.addAll(optional);
        if (!allowed.containsAll(value.keySet())) {
            throw new IllegalArgumentException(name + " contains unsupported fields");
        }
        if (!value.keySet().containsAll(required)) {
            throw new IllegalArgumentException(name + " is missing required fields");
        }
    }

    public static Map<String, String> stringMap(Object value, String field) {
        Map<String, Object> source = map(value, field);
        Map<String, String> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(key, requireString(item, field + '.' + key)));
        return Map.copyOf(result);
    }

    public static String requireString(Object value, String field) {
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(field + " must be a String");
        }
        return text;
    }
}
