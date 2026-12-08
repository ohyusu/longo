package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Optional, explicitly route-bound replay of complete Spring AI 2.1 assistant parts.
 * The Runtime persists only the versioned opaque envelope, never Spring objects.
 */
final class SpringAiReplay {
    private static final int MAX_PARTS = 8_192;
    private static final int MAX_CHARACTERS = ProviderContinuation.MAX_PAYLOAD_CHARACTERS;
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16)
                    .maxDocumentLength(MAX_CHARACTERS).maxStringLength(MAX_CHARACTERS)
                    .maxTokenCount(1_000_000).maxNameLength(256).build())
            .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final SpringAiReplayProtocol protocol;
    private final String protocolId;
    private final String providerId;
    private final String modelId;
    private final String routeHash;

    SpringAiReplay(SpringAiReplayProtocol protocol, String providerId, String modelId, String routeIdentity) {
        this.protocol = Objects.requireNonNull(protocol, "protocol");
        this.protocolId = switch (protocol) {
            case OPENAI_CHAT_COMPLETIONS -> "spring-ai.chat-completions.parts.v1";
            case ANTHROPIC_MESSAGES -> "spring-ai.anthropic-messages.parts.v1";
        };
        this.providerId = ApiValues.requireText(providerId, "providerId", 64);
        this.modelId = ApiValues.requireText(modelId, "modelId", 256);
        // Only a digest of the host's route identity is persisted. Never pass credentials.
        this.routeHash = ExactTextDigests.sha256(ApiValues.requireText(routeIdentity, "routeIdentity", 4_096));
    }

    String executionScope() {
        return ExactTextDigests.sha256(protocolId + ":" + providerId.length() + ":" + providerId
                + ":" + modelId.length() + ":" + modelId + ":" + routeHash);
    }

    void requireModel(String effectiveModel) {
        if (!modelId.equals(effectiveModel)) {
            throw new IllegalArgumentException("Spring AI continuation scope requires the exact configured model");
        }
    }

    AgentMessage capture(AgentMessage visible, List<MessagePart> parts) {
        // Tool exchanges need exact replay. Final answers do not retain private reasoning.
        if (visible.toolCalls().isEmpty()) {
            return visible;
        }
        validateVisible(visible, parts);
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("route", routeHash);
        var encoded = envelope.putArray("parts");
        long weight = 0;
        for (MessagePart part : parts) {
            weight += weight(part);
            if (weight > MAX_CHARACTERS || encoded.size() >= MAX_PARTS) {
                throw invalid("Spring AI continuation exceeds its bounded envelope");
            }
            ObjectNode value = encoded.addObject();
            if (part instanceof TextPart text) {
                value.put("type", "text");
                value.put("text", text.text());
            } else if (part instanceof ReasoningPart reasoning) {
                value.put("type", "reasoning");
                value.put("text", reasoning.text());
                value.put("summary", reasoning.summary());
            } else if (part instanceof ToolCallPart tool) {
                value.put("type", "tool");
                value.put("id", tool.toolCall().id());
                value.put("name", tool.toolCall().name());
                value.put("arguments", tool.toolCall().arguments());
            } else {
                throw invalid("Spring AI continuation contains an unsupported part");
            }
            if (part.payload() != null) {
                ObjectNode payload = value.putObject("payload");
                payload.put("provider", part.payload().provider());
                payload.put("kind", part.payload().kind());
                payload.put("data", part.payload().data());
            }
            ObjectNode attributes = value.putObject("attributes");
            new TreeMap<>(part.attributes()).forEach(attributes::put);
        }
        String payload = JSON.writeValueAsString(envelope);
        return AgentMessage.assistantWithContinuation(visible.id(), visible.requireTextOnly(), visible.toolCalls(),
                new ProviderContinuation(providerId, Optional.of(modelId), protocolId, payload, Optional.of(routeHash)));
    }

    Optional<AssistantMessage> restore(AgentMessage visible) {
        if (visible.toolCalls().isEmpty()) {
            return Optional.empty();
        }
        var candidate = visible.providerContinuation()
                .filter(value -> providerId.equals(value.providerId()) && protocolId.equals(value.protocol())
                        && value.modelId().filter(modelId::equals).isPresent()
                        && value.routeFingerprint().map(routeHash::equals).orElse(true));
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        JsonNode envelope = JSON.readTree(candidate.orElseThrow().payload());
        if (!envelope.isObject()) {
            throw invalid("Invalid Spring AI continuation envelope");
        }
        if (!routeHash.equals(required(envelope, "route"))) {
            // Model switches and endpoint switches carry only portable history.
            return Optional.empty();
        }
        JsonNode values = envelope.get("parts");
        if (values == null || !values.isArray() || values.isEmpty() || values.size() > MAX_PARTS) {
            throw invalid("Invalid Spring AI continuation part list");
        }
        List<MessagePart> parts = new ArrayList<>(values.size());
        for (JsonNode value : values) {
            if (!value.isObject()) {
                throw invalid("Invalid Spring AI continuation part");
            }
            OpaquePayload payload = decodePayload(value.get("payload"));
            Map<String, String> attrs = decodeAttributes(value.get("attributes"));
            MessagePart part = switch (required(value, "type")) {
                case "text" -> new TextPart(required(value, "text"), payload, attrs);
                case "reasoning" -> new ReasoningPart(nullable(value, "text"), nullable(value, "summary"), payload, attrs);
                case "tool" -> new ToolCallPart(new AssistantMessage.ToolCall(required(value, "id"), "function",
                        required(value, "name"), required(value, "arguments")), payload, attrs);
                default -> throw invalid("Unknown Spring AI continuation part kind");
            };
            parts.add(part);
        }
        validateVisible(visible, parts);
        return Optional.of(AssistantMessage.builder().parts(parts).build());
    }

    private void validateVisible(AgentMessage visible, List<MessagePart> parts) {
        if (parts.isEmpty() || parts.size() > MAX_PARTS) {
            throw invalid("Spring AI continuation has an invalid part count");
        }
        long weight = 0;
        for (MessagePart part : parts) {
            if (!supported(part) || StreamingParts.isPartial(part)
                    || part.attributes().containsKey(StreamingParts.PART_INDEX_ATTRIBUTE)
                    || part.attributes().containsKey(StreamingParts.PARTIAL_ATTRIBUTE)) {
                throw invalid("Spring AI continuation requires complete supported parts");
            }
            requireProtocolPart(part);
            weight += weight(part);
            if (weight > MAX_CHARACTERS) {
                throw invalid("Spring AI continuation exceeds its bounded envelope");
            }
            if (part instanceof ToolCallPart tool) {
                SpringAiModel.requireFunctionCall(tool.toolCall());
            }
        }
        AssistantMessage restored = AssistantMessage.builder().parts(parts).build();
        if (!Objects.requireNonNullElse(restored.getText(), "").equals(visible.requireTextOnly())) {
            throw invalid("Spring AI continuation does not match the visible assistant text");
        }
        List<AssistantMessage.ToolCall> restoredCalls = restored.getToolCalls();
        if (restoredCalls.size() != visible.toolCalls().size()) {
            throw invalid("Spring AI continuation does not match the visible Tool calls");
        }
        for (int index = 0; index < restoredCalls.size(); index++) {
            var actual = restoredCalls.get(index);
            ToolCall expected = visible.toolCalls().get(index);
            if (!(expected.input() instanceof ToolInput.Json json)
                    || !expected.id().value().equals(actual.id())
                    || !expected.toolName().equals(actual.name())
                    || !json.raw().equals(actual.arguments())) {
                throw invalid("Spring AI continuation Tool identity or arguments changed");
            }
        }
    }

    private void requireProtocolPart(MessagePart part) {
        OpaquePayload payload = part.payload();
        if (!part.attributes().isEmpty()) {
            throw invalid("Unqualified Spring AI continuation attributes");
        }
        if (!(part instanceof ReasoningPart reasoning)) {
            if (payload != null) {
                throw invalid("Unqualified Spring AI continuation payload");
            }
            return;
        }
        if (reasoning.summary() != null && !reasoning.summary().isEmpty()) {
            throw invalid("Unqualified Spring AI reasoning summary");
        }
        if (protocol == SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS) {
            if (payload != null || reasoning.text() == null) {
                throw invalid("Chat Completions replay requires plain reasoning");
            }
            return;
        }
        if (payload == null || !"anthropic".equals(payload.provider()) || payload.data().isBlank()) {
            throw invalid("Anthropic replay requires a qualified thinking payload");
        }
        if ("signature".equals(payload.kind())) {
            return;
        }
        if ("redacted_thinking".equals(payload.kind())
                && (reasoning.text() == null || reasoning.text().isEmpty())) {
            return;
        }
        throw invalid("Unqualified Anthropic thinking payload");
    }

    private static boolean supported(MessagePart part) {
        return part instanceof TextPart || part instanceof ReasoningPart || part instanceof ToolCallPart;
    }

    private static OpaquePayload decodePayload(JsonNode value) {
        if (value == null) {
            return null;
        }
        if (!value.isObject()) {
            throw invalid("Invalid Spring AI continuation payload");
        }
        return new OpaquePayload(required(value, "provider"), required(value, "kind"), required(value, "data"));
    }

    private static Map<String, String> decodeAttributes(JsonNode value) {
        if (value == null || !value.isObject() || value.size() > 64) {
            throw invalid("Invalid Spring AI continuation attributes");
        }
        Map<String, String> attributes = new LinkedHashMap<>();
        for (var entry : value.properties()) {
            if (entry.getKey().length() > 256 || !entry.getValue().isString()
                    || entry.getValue().stringValue().length() > 8_192) {
                throw invalid("Invalid Spring AI continuation attribute");
            }
            attributes.put(entry.getKey(), entry.getValue().stringValue());
        }
        return Map.copyOf(attributes);
    }

    private static String required(JsonNode value, String name) {
        String text = nullable(value, name);
        if (text == null) {
            throw invalid("Missing Spring AI continuation field");
        }
        return text;
    }

    private static String nullable(JsonNode value, String name) {
        JsonNode field = value.get(name);
        if (field == null || field.isNull()) {
            return null;
        }
        if (!field.isString()) {
            throw invalid("Invalid Spring AI continuation field");
        }
        return field.stringValue();
    }

    private static long size(String value) {
        return value == null ? 0 : value.length();
    }

    private static long weight(MessagePart part) {
        long total = 64;
        if (part.attributes().size() > 64) {
            throw invalid("Spring AI continuation has too many attributes");
        }
        for (var entry : part.attributes().entrySet()) {
            if (entry.getKey().length() > 256 || entry.getValue().length() > 8_192) {
                throw invalid("Spring AI continuation attribute exceeds its limit");
            }
            total += entry.getKey().length() + entry.getValue().length();
        }
        if (part.payload() != null) {
            total += size(part.payload().provider()) + size(part.payload().kind()) + size(part.payload().data());
        }
        if (part instanceof TextPart text) {
            total += size(text.text());
        } else if (part instanceof ReasoningPart reasoning) {
            total += size(reasoning.text()) + size(reasoning.summary());
        } else if (part instanceof ToolCallPart tool) {
            total += size(tool.toolCall().id()) + size(tool.toolCall().name()) + size(tool.toolCall().arguments());
        }
        return total;
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    /**
     * Bounded capture of indexed Spring AI 2.1 response parts. Partial Tool calls
     * remain observations in SpringAiStreamAccumulator; only complete calls are retained here.
     */
    static final class StreamParts {
        private final TreeMap<Integer, Slot> slots = new TreeMap<>();
        private long weight;
        private boolean unavailable;

        void accept(AssistantMessage message) {
            if (unavailable) {
                return;
            }
            try {
                for (MessagePart incoming : message.getParts()) {
                    if (incoming instanceof ToolCallPart && StreamingParts.isPartial(incoming)) {
                        continue;
                    }
                    if (incoming instanceof TextPart text && text.text().isEmpty() && text.payload() == null
                            && StreamingParts.partIndex(incoming) == null) {
                        continue;
                    }
                    Integer index = StreamingParts.partIndex(incoming);
                    if (!supported(incoming) || index == null || index < 0
                            || (!slots.containsKey(index) && slots.size() >= MAX_PARTS)) {
                        throw invalid("Spring AI continuation requires indexed supported stream parts");
                    }
                    weight += weight(incoming);
                    if (weight > MAX_CHARACTERS) {
                        throw invalid("Spring AI continuation stream exceeds its bounded envelope");
                    }
                    slots.computeIfAbsent(index, ignored -> new Slot()).accept(incoming);
                }
            } catch (IllegalArgumentException invalid) {
                // Plain final answers do not need replay. Do not retain an
                // unbounded or ambiguous private transcript while awaiting the terminal.
                unavailable = true;
                slots.clear();
            }
        }

        List<MessagePart> finish() {
            if (unavailable) {
                throw invalid("Spring AI stream cannot prove an exact tool-round continuation");
            }
            return slots.values().stream().map(Slot::part).toList();
        }
    }

    private static final class Slot {
        private MessagePart source;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder summary = new StringBuilder();
        private boolean textPresent;
        private boolean summaryPresent;
        private boolean completed;
        private OpaquePayload payload;
        private final Map<String, String> attrs = new LinkedHashMap<>();

        void accept(MessagePart incoming) {
            if (completed || (source != null && source.getClass() != incoming.getClass())) {
                throw invalid("Spring AI changed a completed or typed content part");
            }
            boolean partial = StreamingParts.isPartial(incoming);
            MessagePart clean = StreamingParts.strip(incoming);
            clean.attributes().forEach((key, value) -> {
                String previous = attrs.putIfAbsent(key, value);
                if (previous != null && !previous.equals(value)) {
                    throw invalid("Spring AI changed a continuation part attribute");
                }
            });
            if (clean.payload() != null) {
                if (payload != null && !payload.equals(clean.payload())) {
                    throw invalid("Spring AI changed a continuation payload");
                }
                payload = clean.payload();
            }
            if (clean instanceof TextPart value) {
                textPresent = true;
                append(text, value.text(), partial);
            } else if (clean instanceof ReasoningPart reasoning) {
                if (reasoning.text() != null) {
                    textPresent = true;
                    append(text, reasoning.text(), partial);
                }
                if (reasoning.summary() != null) {
                    summaryPresent = true;
                    append(summary, reasoning.summary(), partial);
                }
            }
            source = clean;
            completed = !partial;
        }

        private static void append(StringBuilder target, String value, boolean partial) {
            if (partial) {
                target.append(value);
            } else {
                if (!value.startsWith(target.toString())) {
                    throw invalid("Spring AI continuation snapshot conflicts with its fragments");
                }
                target.setLength(0);
                target.append(value);
            }
        }

        MessagePart part() {
            Map<String, String> attributes = Map.copyOf(attrs);
            if (source instanceof TextPart) {
                return new TextPart(text.toString(), payload, attributes);
            }
            if (source instanceof ReasoningPart) {
                return new ReasoningPart(textPresent ? text.toString() : null,
                        summaryPresent ? summary.toString() : null, payload, attributes);
            }
            if (source instanceof ToolCallPart tool && completed) {
                return new ToolCallPart(tool.toolCall(), payload, attributes);
            }
            throw invalid("Spring AI continuation contains an incomplete Tool call");
        }
    }
}
