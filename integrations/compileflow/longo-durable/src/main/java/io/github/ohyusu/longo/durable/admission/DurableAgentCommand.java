package io.github.ohyusu.longo.durable.admission;

import java.time.temporal.ChronoUnit;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Portable, exact application input. The definition is a capability digest, never a mutable alias.
 * deadline is an optional absolute end-to-end business deadline, including queue time; null means no deadline.
 * A null sessionId is stateless; a null historyHead selects committed history at application time.
 */
public record DurableAgentCommand(String requestId, String definitionDigest, AgentRequest request, String sessionId,
        Long historyHead, Instant deadline) {
    private static final JsonMapper JSON = JsonMapper
        .builder()
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();

    /**
     * Validates exact invocation facts and stores the deadline at microsecond precision.
     *
     * @param requestId scope-local request identity retained across admission retries
     * @param definitionDigest digest of the exact application capability definition
     * @param request messages, metadata and limits that form the invocation intent
     * @param sessionId target Session identity, or null for a stateless invocation
     * @param historyHead committed history horizon, or null to select it when applied
     * @param deadline absolute deadline including queue time, or null for no deadline
     * @throws IllegalArgumentException if an identity, digest or history horizon is invalid,
     *         or a stateless invocation declares a history horizon
     * @throws NullPointerException if a required identity or request is null
     */
    public DurableAgentCommand {
        requestId = text(requestId, "requestId", 160);
        definitionDigest = EvidenceDigests.require(definitionDigest);
        Objects.requireNonNull(request, "request");
        if (sessionId != null) {
            sessionId = text(sessionId, "sessionId", 160);
        } else if (historyHead != null) {
            throw new IllegalArgumentException("Stateless input has no history horizon");
        }
        if (historyHead != null && historyHead < 0) {
            throw new IllegalArgumentException("historyHead must be nonnegative");
        }
        if (deadline != null) {
            deadline = deadline.truncatedTo(ChronoUnit.MICROS);
        }
    }

    /**
     * Canonical full intent, including message identities, budgets and history policy.
     *
     * @return newly encoded canonical bytes used for exact intent comparison and retention
     */
    public byte[] encode() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("schema", "compileflow-agent.command/v1");
        value.put("requestId", requestId);
        value.put("definitionDigest", definitionDigest);
        value.put("messages", AgentObservationCodec.encodeMessages(request.messages()));
        value.put("metadata", request.metadata());
        value.put("limits", AgentRunLimitsCodec.encode(request.limits()));
        value.put("sessionId", sessionId);
        value.put("historyHead", historyHead);
        value.put("deadline", deadline == null ? null : deadline.toString());
        return JSON.writeValueAsBytes(value);
    }

    /**
     * Decodes exactly the retained canonical format emitted by {@link #encode()}. This is not a
     * permissive request parser: unknown fields or lossy numeric conversions cannot change intent.
     *
     * @param bytes exact retained bytes previously emitted by {@code encode()}
     * @return the command whose re-encoding is byte-for-byte equal to the retained input
     * @throws IllegalArgumentException if the schema, command facts or canonical encoding do not match
     */
    public static DurableAgentCommand decode(byte[] bytes) {
        Map<?, ?> value = JSON.readValue(bytes, Map.class);
        if (!"compileflow-agent.command/v1".equals(value.get("schema")) || value.size() != 9) {
            throw new IllegalArgumentException("Unknown retained command schema");
        }
        @SuppressWarnings("unchecked")
        Map<String, String> metadata = (Map<String, String>) value.get("metadata");
        @SuppressWarnings("unchecked")
        Map<String, Object> limits = (Map<String, Object>) value.get("limits");
        var request = new AgentRequest(AgentObservationCodec.decodeMessages(value.get("messages")), metadata,
                AgentRunLimitsCodec.decode(limits));
        var command = new DurableAgentCommand((String) value.get("requestId"), (String) value.get("definitionDigest"),
                request, (String) value.get("sessionId"),
                value.get("historyHead") == null ? null : ((Number) value.get("historyHead")).longValue(),
                value.get("deadline") == null ? null : Instant.parse((String) value.get("deadline")));
        if (!Arrays.equals(bytes, command.encode())) {
            throw new IllegalArgumentException("Retained command is not canonical or changes its original intent");
        }
        return command;
    }

    private static String text(String value, String name, int maximum) {
        if (Objects.requireNonNull(value, name).isBlank() || value.length() > maximum) {
            throw new IllegalArgumentException(name + " must be nonblank and bounded");
        }
        return value;
    }
}
