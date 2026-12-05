package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exposes bounded exact re-access only while canonical Tool results may be
 * projected out of the Provider-visible conversation.
 */
public final class ProjectedContextInspectToolProvider implements ToolProvider {
    private static final int MAX_BYTES = 256 * 1_024;
    private static final int MAX_QUERY_CHARACTERS = 1_024;
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String INPUT_SCHEMA =
            """
            {"type":"object","additionalProperties":false,"required":["toolCallId"],
             "properties":{"toolCallId":{"type":"string","minLength":1,"maxLength":256},
               "query":{"type":"string","minLength":1,"maxLength":1024},
               "offsetBytes":{"type":"integer","minimum":0},
               "maxBytes":{"type":"integer","minimum":1,"maximum":262144}}}
            """;
    private static final String OUTPUT_SCHEMA =
            """
            {"type":"object","additionalProperties":false,
             "required":["toolCallId","toolName","outcome","sha256","totalBytes","offsetBytes",
                         "nextOffsetBytes","truncated","content"],
             "properties":{"toolCallId":{"type":"string"},"toolName":{"type":"string"},
               "outcome":{"type":"string"},"sha256":{"type":"string"},
               "totalBytes":{"type":"integer"},"offsetBytes":{"type":"integer"},
               "nextOffsetBytes":{"type":"integer"},"truncated":{"type":"boolean"},
               "matchOffsetBytes":{"type":"integer"},"querySha256":{"type":"string"},
               "content":{"type":"string"}}}
            """;
    private final ToolResultCompactionProjector projector;
    private final ToolExchangeCheckpointProjector exchangeCheckpoint;
    private final ConversationCompactionProjector conversationCompaction;

    public ProjectedContextInspectToolProvider(ToolResultCompactionProjector projector) {
        this(projector, null, null);
    }

    public ProjectedContextInspectToolProvider(ToolResultCompactionProjector projector,
            ToolExchangeCheckpointProjector exchangeCheckpoint) {
        this(projector, exchangeCheckpoint, null);
    }

    public ProjectedContextInspectToolProvider(ToolResultCompactionProjector projector,
            ToolExchangeCheckpointProjector exchangeCheckpoint,
            ConversationCompactionProjector conversationCompaction) {
        this.projector = Objects.requireNonNull(projector, "projector");
        this.exchangeCheckpoint = exchangeCheckpoint;
        this.conversationCompaction = conversationCompaction;
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("projected-context-inspect", "2");
    }

    @Override
    public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
        Objects.requireNonNull(context, "context");
        if (!projector.mayProject(context.conversation(), context)
                && (exchangeCheckpoint == null || !exchangeCheckpoint.mayProject(context.conversation(), context))
                && (conversationCompaction == null
                || !conversationCompaction.mayProject(context.conversation(), context))) {
            return CompletableFuture.completedFuture(List.of());
        }
        List<AgentMessage> canonical = List.copyOf(context.conversation());
        Tool tool = Tool
            .builder("context_inspect")
            .description(
                    "Read a bounded exact slice of a prior canonical Tool result by tool-call id. "
                    + "Optionally provide query to find the next exact literal match at or after offsetBytes and "
                    + "read from that match, avoiding sequential scans of a projected long result. "
                    + "Use only when a projected-result marker omitted bytes needed for the current task.")
            .inputSchema(INPUT_SCHEMA)
            .outputSchema(OUTPUT_SCHEMA)
            .effect(EffectKind.READ_ONLY)
            .timeout(Duration.ofSeconds(10))
            .synchronous((invocation, execution) -> inspect(canonical, invocation.input().raw()))
            .build();
        return CompletableFuture.completedFuture(List.of(tool));
    }

    private static ToolResult inspect(List<AgentMessage> canonical, String rawInput) {
        try {
            JsonNode input = JSON.readTree(rawInput);
            if (input == null || !input.isObject()) {
                return ToolResult.failure("context.inspect-invalid", "Input must be a JSON object");
            }
            String callId = requiredText(input.get("toolCallId"), "toolCallId");
            int offset = optionalInt(input.get("offsetBytes"), 0, 0, Integer.MAX_VALUE, "offsetBytes");
            int maximum = optionalInt(input.get("maxBytes"), 64 * 1_024, 1, MAX_BYTES, "maxBytes");
            String query = optionalText(input.get("query"), "query", MAX_QUERY_CHARACTERS);
            AgentMessage message = canonical
                .stream()
                .filter(candidate -> candidate.role() == MessageRole.TOOL
                        && candidate.inResponseTo().map(value -> value.value().equals(callId)).orElse(false))
                .findFirst()
                .orElse(null);
            if (message == null) {
                return ToolResult.failure("context.inspect-not-found",
                        "No Tool result in the current canonical Session matches toolCallId=" + callId);
            }
            String content;
            try {
                var payload = message.toolResultPayload().orElseThrow();
                content = payload.structuredJson().orElseGet(payload::requireTextOnly);
            } catch (IllegalStateException nonText) {
                return ToolResult.failure("context.inspect-non-text", "The referenced Tool result is not text JSON");
            }
            byte[] bytes = encodeUtf8(content, "Canonical Tool result");
            if (offset > bytes.length || !utf8Boundary(bytes, offset)) {
                return ToolResult.failure("context.inspect-offset",
                        "offsetBytes must be a UTF-8 boundary between 0 and " + bytes.length);
            }
            byte[] queryBytes = query == null ? null : encodeUtf8(query, "query");
            if (queryBytes != null) {
                int match = indexOf(bytes, queryBytes, offset);
                if (match < 0) {
                    return ToolResult.failure("context.inspect-no-match",
                            "No exact literal match exists at or after offsetBytes=" + offset);
                }
                offset = match;
            }
            int end = Math.min(bytes.length, offset + maximum);
            while (end > offset && !utf8Boundary(bytes, end)) {
                end--;
            }
            if (end == offset && offset < bytes.length) {
                return ToolResult.failure("context.inspect-window",
                        "maxBytes is too small to include the next complete UTF-8 code point");
            }
            String slice = new String(bytes, offset, end - offset, StandardCharsets.UTF_8);
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("toolCallId", callId);
            output.put("toolName", message.toolResult().orElseThrow().toolName());
            output.put("outcome", message.toolResult().orElseThrow().outcome().name());
            output.put("sha256", sha256(bytes));
            output.put("totalBytes", bytes.length);
            output.put("offsetBytes", offset);
            output.put("nextOffsetBytes", end);
            output.put("truncated", end < bytes.length);
            if (queryBytes != null) {
                output.put("matchOffsetBytes", offset);
                output.put("querySha256", sha256(queryBytes));
            }
            output.put("content", slice);
            return ToolResult.successJson(JSON.writeValueAsString(output));
        } catch (JacksonException invalid) {
            return ToolResult.failure("context.inspect-invalid", "Input must be valid JSON");
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("context.inspect-invalid", invalid.getMessage());
        }
    }

    private static String requiredText(JsonNode value, String name) {
        if (value == null || !value.isString() || value.stringValue().isBlank() || value.stringValue().length() > 256) {
            throw new IllegalArgumentException(name + " must be bounded non-blank text");
        }
        return value.stringValue();
    }

    private static String optionalText(JsonNode value, String name, int maximum) {
        if (value == null) {
            return null;
        }
        if (!value.isString() || value.stringValue().isBlank() || value.stringValue().length() > maximum) {
            throw new IllegalArgumentException(name + " must be bounded non-blank text");
        }
        return value.stringValue();
    }

    private static int optionalInt(JsonNode value, int fallback, int minimum, int maximum, String name) {
        if (value == null) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        int result = value.intValue();
        if (result < minimum || result > maximum) {
            throw new IllegalArgumentException(name + " is outside its bound");
        }
        return result;
    }

    private static byte[] encodeUtf8(String value, String name) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException(name + " cannot be represented exactly as UTF-8", invalid);
        }
    }

    private static boolean utf8Boundary(byte[] bytes, int offset) {
        return offset == 0 || offset == bytes.length || (bytes[offset] & 0xc0) != 0x80;
    }

    private static int indexOf(byte[] content, byte[] query, int start) {
        if (query.length == 0 || query.length > content.length - start) {
            return -1;
        }
        int[] prefix = new int[query.length];
        for (int index = 1, matched = 0; index < query.length; index++) {
            while (matched > 0 && query[index] != query[matched]) {
                matched = prefix[matched - 1];
            }
            if (query[index] == query[matched]) {
                matched++;
            }
            prefix[index] = matched;
        }
        for (int index = start, matched = 0; index < content.length; index++) {
            while (matched > 0 && content[index] != query[matched]) {
                matched = prefix[matched - 1];
            }
            if (content[index] == query[matched]) {
                matched++;
            }
            if (matched == query.length) {
                return index - query.length + 1;
            }
        }
        return -1;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }
}
