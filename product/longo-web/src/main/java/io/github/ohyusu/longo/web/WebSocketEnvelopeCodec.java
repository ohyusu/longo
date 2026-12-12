package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Strict bounded codec for transport envelopes around the existing App Protocol.
 */
final class WebSocketEnvelopeCodec {
    static final int VERSION = 1;
    static final int MAX_REPLAY_FRAMES = 2_048;
    static final int MAX_MESSAGE_BYTES = 2 * AppProtocolLimits.MAX_FRAME_BYTES + 4_096;
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(12)
            .maxDocumentLength(MAX_MESSAGE_BYTES)
            .maxTokenCount(50_000)
            .maxNumberLength(20)
            .maxStringLength(AppProtocolLimits.MAX_FRAME_BYTES + 512)
            .maxNameLength(128)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON).build();

    private WebSocketEnvelopeCodec() {
    }

    static ClientMessage decode(String message) {
        Objects.requireNonNull(message, "message");
        if (message.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException("WebSocket message exceeds the configured byte limit");
        }
        final JsonNode root;
        try {
            root = MAPPER.readTree(message);
        } catch (JacksonException invalid) {
            throw new IllegalArgumentException("WebSocket message is not strict JSON", invalid);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("WebSocket message must be a JSON object");
        }
        JsonNode type = root.get("type");
        if (type == null || !type.isString()) {
            throw new IllegalArgumentException("WebSocket message requires a string type");
        }
        return switch (type.stringValue()) {
            case "client_hello" -> hello(root);
            case "app_frame" -> clientAppFrame(root);
            default -> throw new IllegalArgumentException("Unknown WebSocket message type");
        };
    }

    static String serverHello(String epoch, String connectionId, long nextSequence) {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("cursorReplay", true);
        capabilities.put("resyncSnapshots", true);
        capabilities.put("volatileBatching", true);
        capabilities.put("maxInboundFrameBytes", AppProtocolLimits.MAX_FRAME_BYTES);
        capabilities.put("maxReplayFrames", MAX_REPLAY_FRAMES);
        Map<String, Object> result = base("server_hello", epoch);
        result.put("connectionId", connectionId);
        result.put("nextSeq", nextSequence);
        result.put("capabilities", capabilities);
        return encode(result);
    }

    static String appFrame(String epoch, long sequence, String payload) {
        Map<String, Object> result = sequenced("app_frame", epoch, sequence);
        result.put("payload", payload);
        return encode(result);
    }

    static String appFrame(String epoch, long sequence, String payload, String targetClientFrameId) {
        Map<String, Object> result = sequenced("app_frame", epoch, sequence);
        result.put("payload", payload);
        result.put("targetClientFrameId", targetClientFrameId);
        return encode(result);
    }

    static String clientAck(String epoch, long sequence, String clientFrameId) {
        Map<String, Object> result = sequenced("client_ack", epoch, sequence);
        result.put("clientFrameId", clientFrameId);
        return encode(result);
    }

    static String appFrames(String epoch, long sequence, List<String> payloads) {
        Map<String, Object> result = sequenced("app_frames", epoch, sequence);
        result.put("payloads", List.copyOf(payloads));
        return encode(result);
    }

    static String resync(String epoch, long sequence, String reason) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("appProtocol", "reinitialize_required");
        snapshot.put("activeOutcome", "unknown");
        snapshot.put("sessionResume", "java_authoritative");
        Map<String, Object> result = sequenced("resync_snapshot", epoch, sequence);
        result.put("reason", reason);
        result.put("resumeCursor", sequence);
        result.put("snapshot", snapshot);
        return encode(result);
    }

    static String fault(String epoch, long sequence, String reason) {
        Map<String, Object> result = sequenced("host_fault", epoch, sequence);
        result.put("reason", reason);
        return encode(result);
    }

    static boolean volatileAppFrame(String payload) {
        try {
            JsonNode root = MAPPER.readTree(payload);
            if (root == null || !root.isObject()) {
                return false;
            }
            JsonNode method = root.get("method");
            JsonNode params = root.get("params");
            if (method == null || !method.isString() || !method.stringValue().equals("run/event") || params == null
                    || !params.isObject()) {
                return false;
            }
            JsonNode type = params.get("type");
            JsonNode authoritative = params.get("authoritative");
            return type != null && type.isString() && authoritative != null && authoritative.isBoolean()
                    && !authoritative.booleanValue()
                    && (type.stringValue().equals("assistant/delta")
                    || type.stringValue().equals("assistant/tool-call-delta")
                    || type.stringValue().equals("provider/progress") || type.stringValue().equals("tool/progress"));
        } catch (JacksonException invalid) {
            return false;
        }
    }

    /**
     * Returns the request identity carried by an App Protocol response. Server
     * notifications deliberately return {@code null}: they belong to the
     * Java-authoritative replay stream rather than to one Renderer request.
     */
    static String responseTarget(String payload) {
        try {
            JsonNode root = MAPPER.readTree(payload);
            if (root == null || !root.isObject() || root.has("method")) {
                return null;
            }
            JsonNode version = root.get("jsonrpc");
            JsonNode id = root.get("id");
            if (version == null || !version.isString() || !version.stringValue().equals("2.0") || id == null
                    || !id.isString() || !id.stringValue().matches("[A-Za-z0-9_-]{1,160}")) {
                return null;
            }
            return id.stringValue();
        } catch (JacksonException invalid) {
            return null;
        }
    }

    private static ClientHello hello(JsonNode root) {
        exact(root, Set.of("type", "protocolVersion", "epoch", "cursor", "capability"));
        JsonNode version = root.get("protocolVersion");
        JsonNode epoch = root.get("epoch");
        JsonNode cursor = root.get("cursor");
        JsonNode capability = root.get("capability");
        if (version == null || !version.isInt() || version.intValue() != VERSION || epoch == null || !epoch.isString()
                || capability == null || !capability.isString() || cursor == null
                || (!cursor.isNull() && (!cursor.isIntegralNumber() || !cursor.canConvertToLong()))) {
            throw new IllegalArgumentException("client_hello has invalid fields");
        }
        String epochValue = epoch.stringValue();
        String capabilityValue = capability.stringValue();
        if ((!epochValue.isEmpty() && !epochValue.matches("[A-Za-z0-9_-]{22}"))
                || (!capabilityValue.isEmpty() && !capabilityValue.matches("[A-Za-z0-9_-]{43}"))) {
            throw new IllegalArgumentException("client_hello credentials have invalid shape");
        }
        Long cursorValue = cursor.isNull() ? null : cursor.longValue();
        if (cursorValue != null && cursorValue < 0) {
            throw new IllegalArgumentException("client_hello cursor must be non-negative");
        }
        return new ClientHello(epochValue, cursorValue, capabilityValue);
    }

    private static AppFrame clientAppFrame(JsonNode root) {
        exact(root, Set.of("type", "clientFrameId", "payload"));
        JsonNode clientFrameId = root.get("clientFrameId");
        JsonNode payload = root.get("payload");
        if (clientFrameId == null || !clientFrameId.isString()
                || !clientFrameId.stringValue().matches("[A-Za-z0-9_-]{1,160}") || payload == null
                || !payload.isString()) {
            throw new IllegalArgumentException("app_frame requires a bounded identity and payload");
        }
        String value = payload.stringValue();
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("app_frame payload must be valid Unicode");
        }
        byte[] frame = value.getBytes(StandardCharsets.UTF_8);
        if (frame.length < 1 || frame.length > AppProtocolLimits.MAX_FRAME_BYTES
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("app_frame payload violates JSONL frame bounds");
        }
        // A transport receipt and the Java response must name the same request.
        // Reuse the App Protocol decoder; the gateway keeps no second request ledger.
        if (!clientFrameId.stringValue().equals(ProtocolJson.request(frame).id())) {
            throw new IllegalArgumentException("clientFrameId must match the App Protocol request id");
        }
        return new AppFrame(clientFrameId.stringValue(), value);
    }

    private static Map<String, Object> base(String type, String epoch) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type);
        result.put("protocolVersion", VERSION);
        result.put("epoch", epoch);
        return result;
    }

    private static Map<String, Object> sequenced(String type, String epoch, long sequence) {
        Map<String, Object> result = base(type, epoch);
        result.put("seq", sequence);
        return result;
    }

    private static void exact(JsonNode node, Set<String> expected) {
        List<String> names = new ArrayList<>();
        node
            .propertyStream()
            .forEach(entry -> names.add(entry.getKey()));
        if (!Set.copyOf(names).equals(expected) || names.size() != expected.size()) {
            throw new IllegalArgumentException("WebSocket message contains missing or unknown fields");
        }
    }

    private static String encode(Map<String, Object> value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException impossible) {
            throw new IllegalStateException("Could not encode a fixed WebSocket envelope", impossible);
        }
    }

    sealed interface ClientMessage permits ClientHello, AppFrame {
    }

    record ClientHello(String epoch, Long cursor, String capability) implements ClientMessage {}

    record AppFrame(String clientFrameId, String payload) implements ClientMessage {}
}
