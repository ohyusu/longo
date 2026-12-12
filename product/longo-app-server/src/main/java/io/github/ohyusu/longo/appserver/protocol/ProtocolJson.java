package io.github.ohyusu.longo.appserver.protocol;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.concurrent.CompletionException;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.type.LogicalType;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Strict bounded JSON-RPC-shaped frame codec.
 */
public final class ProtocolJson {
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(32)
            .maxDocumentLength(AppProtocolLimits.MAX_FRAME_BYTES)
            .maxTokenCount(100_000)
            .maxNumberLength(32)
            .maxStringLength(AppProtocolLimits.MAX_FRAME_BYTES)
            .maxNameLength(256)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper
        .builder(JSON)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
        .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .withCoercionConfig(LogicalType.Textual, coercion -> coercion
            .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
        .build();
    private static final Set<String> REQUEST_FIELDS = Set.of("jsonrpc", "id", "method", "params");

    private ProtocolJson() {
    }

    public static Request request(byte[] bytes) {
        final JsonNode node;
        try {
            node = MAPPER.readTree(bytes);
        } catch (JacksonException invalid) {
            throw new ProtocolFailure(-32700, AppProtocol.AppErrorReason.PARSE_ERROR, "Frame is not strict JSON", null,
                    invalid);
        }
        if (node == null || !node.isObject()) {
            throw new ProtocolFailure(-32600, AppProtocol.AppErrorReason.INVALID_REQUEST,
                    "Request frame must be an object", null);
        }
        rejectUnknown(node, REQUEST_FIELDS, "request");
        JsonNode version = node.get("jsonrpc");
        JsonNode id = node.get("id");
        JsonNode method = node.get("method");
        JsonNode params = node.get("params");
        if (version == null || !version.isString() || !version.stringValue().equals("2.0") || id == null
                || !id.isString() || method == null || !method.isString() || params == null || !params.isObject()) {
            throw new ProtocolFailure(-32600, AppProtocol.AppErrorReason.INVALID_REQUEST,
                    "Request requires jsonrpc=2.0, string id/method, and object params",
                    id != null && id.isString() ? boundedId(id.stringValue()) : null);
        }
        return new Request(boundedId(id.stringValue()), boundedMethod(method.stringValue()), params);
    }

    public static <T> T params(Request request, Class<T> type) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(type, "type");
        if (!type.isRecord()) {
            throw new IllegalArgumentException("Protocol parameter type must be a record");
        }
        Set<String> fields = new HashSet<>();
        ObjectNode binding = (ObjectNode) request.params();
        for (RecordComponent component : type.getRecordComponents()) {
            fields.add(component.getName());
            JsonNode value = request.params().get(component.getName());
            if (component.getType() == Optional.class) {
                if (value == null) {
                    if (binding == request.params()) {
                        binding = binding.deepCopy();
                    }
                    binding.putNull(component.getName());
                } else if (value.isNull()) {
                    throw invalidParams(request.id(), "Null parameter: " + component.getName(), null);
                }
            } else if (value == null) {
                throw invalidParams(request.id(), "Missing parameter: " + component.getName(), null);
            }
        }
        rejectUnknown(request.params(), fields, "params", request.id());
        try {
            return MAPPER.treeToValue(binding, type);
        } catch (RuntimeException invalid) {
            if (invalid instanceof ProtocolFailure known) {
                throw known;
            }
            throw invalidParams(request.id(), safeMessage(invalid), invalid);
        }
    }

    public static byte[] result(String id, Object result) {
        var frame = new java.util.LinkedHashMap<String, Object>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", boundedId(id));
        frame.put("result", Objects.requireNonNull(result, "result"));
        return write(frame, id);
    }

    public static byte[] error(String id, int code, AppProtocol.AppErrorReason reason, String message) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        if (id == null) {
            frame.putNull("id");
        } else {
            frame.put("id", boundedId(id));
        }
        ObjectNode error = frame.putObject("error");
        error.put("code", code);
        error.put("message", bounded(message, "message", 2_048));
        error.putObject("data").put("reasonCode", Objects.requireNonNull(reason, "reason").code());
        return write(frame);
    }

    public static byte[] notification(String method, Object params) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("method", boundedMethod(method));
        frame.set("params", MAPPER.valueToTree(Objects.requireNonNull(params, "params")));
        return write(frame);
    }

    public static String fingerprint(Request request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(request.method().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            updateCanonical(digest, request.params());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static void updateCanonical(MessageDigest digest, JsonNode value) {
        if (value.isObject()) {
            digest.update((byte) '{');
            ArrayList<String> names = new ArrayList<>();
            value.propertyNames().forEach(names::add);
            names.sort(String::compareTo);
            for (String name : names) {
                updateText(digest, name);
                updateCanonical(digest, value.get(name));
            }
            digest.update((byte) '}');
            return;
        }
        if (value.isArray()) {
            digest.update((byte) '[');
            for (JsonNode item : value) {
                updateCanonical(digest, item);
            }
            digest.update((byte) ']');
            return;
        }
        if (value.isString()) {
            digest.update((byte) 's');
            updateText(digest, value.stringValue());
            return;
        }
        if (value.isBoolean()) {
            digest.update((byte) (value.booleanValue() ? 't' : 'f'));
            return;
        }
        if (value.isNull()) {
            digest.update((byte) 'n');
            return;
        }
        if (value.isNumber()) {
            digest.update((byte) 'd');
            updateText(digest, value.toString());
            return;
        }
        throw new IllegalArgumentException("Request params contain an unsupported JSON value");
    }

    private static void updateText(MessageDigest digest, String value) {
        ExactTextDigests.updateFramed(digest, value);
    }

    private static byte[] write(Object value) {
        return write(value, null);
    }

    private static byte[] write(Object value, String requestId) {
        BoundedFrameOutputStream output = new BoundedFrameOutputStream();
        try {
            MAPPER.writeValue(output, value);
            return output.bytes.toByteArray();
        } catch (RuntimeException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof FrameLimitExceeded) {
                    throw new ProtocolFailure(-32603, AppProtocol.AppErrorReason.FRAME_TOO_LARGE,
                            "Server frame exceeds the configured byte limit", requestId, failure);
                }
            }
            if (failure instanceof JacksonException) {
                throw new IllegalStateException("Could not encode protocol frame", failure);
            }
            throw failure;
        }
    }

    private static final class BoundedFrameOutputStream extends java.io.OutputStream {
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();

        @Override
        public void write(int value) {
            requireCapacity(1);
            bytes.write(value);
        }

        @Override
        public void write(byte[] value, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, value.length);
            requireCapacity(length);
            bytes.write(value, offset, length);
        }

        private void requireCapacity(int length) {
            if (length > AppProtocolLimits.MAX_FRAME_BYTES - bytes.size()) {
                throw new FrameLimitExceeded();
            }
        }
    }

    private static final class FrameLimitExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static void rejectUnknown(JsonNode object, Set<String> allowed, String name) {
        rejectUnknown(object, allowed, name, null);
    }

    private static void rejectUnknown(JsonNode object, Set<String> allowed, String name, String id) {
        for (String field : object.propertyNames()) {
            if (!allowed.contains(field)) {
                throw new ProtocolFailure(name.equals("request") ? -32600 : -32602,
                        name.equals("request") ? AppProtocol.AppErrorReason.INVALID_REQUEST : AppProtocol.AppErrorReason.INVALID_PARAMS,
                        "Unknown " + name + " field: " + field, id);
            }
        }
    }

    private static ProtocolFailure invalidParams(String id, String message, Throwable cause) {
        return new ProtocolFailure(-32602, AppProtocol.AppErrorReason.INVALID_PARAMS, message, id, cause);
    }

    private static String boundedId(String value) {
        String id = Objects.requireNonNull(value, "id");
        if (id.isBlank() || id.length() > 160) {
            throw new ProtocolFailure(-32600, AppProtocol.AppErrorReason.INVALID_REQUEST,
                    "id must contain 1-160 characters", null);
        }
        // JSON-RPC string identities are opaque correlation values. Validate
        // their bound, but never normalize or trim them on the wire.
        return id;
    }

    private static String boundedMethod(String value) {
        String method = Objects.requireNonNull(value, "method");
        if (method.isEmpty() || method.length() > 128) {
            throw new ProtocolFailure(-32600, AppProtocol.AppErrorReason.INVALID_REQUEST,
                    "method must contain 1-128 characters", null);
        }
        if (!method.equals("initialize") && !method.matches("[a-z][A-Za-z0-9-]*(/[a-z][A-Za-z0-9-]*)+")) {
            throw new ProtocolFailure(-32600, AppProtocol.AppErrorReason.INVALID_REQUEST, "Invalid request method", null);
        }
        return method;
    }

    private static String bounded(String value, String name, int maximum) {
        String result = Objects.requireNonNull(value, name).trim();
        if (result.isEmpty() || result.length() > maximum) {
            throw new ProtocolFailure(-32600, AppProtocol.AppErrorReason.INVALID_REQUEST,
                    name + " must contain 1-" + maximum + " characters", null);
        }
        return result;
    }

    private static String safeMessage(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null
                && (current instanceof CompletionException
                || current instanceof InvocationTargetException)) {
            current = current.getCause();
        }
        String message = current.getMessage();
        if (message == null || message.isBlank()) {
            return current.getClass().getSimpleName();
        }
        return message.length() <= 1_024 ? message : message.substring(0, 1_024);
    }

    public record Request(String id, String method, JsonNode params) {
        public Request {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(params, "params");
        }
    }

    public static final class ProtocolFailure extends IllegalArgumentException {
        private final int rpcCode;
        private final AppProtocol.AppErrorReason reason;
        private final String requestId;

        public ProtocolFailure(int rpcCode, AppProtocol.AppErrorReason reason, String message, String requestId) {
            this(rpcCode, reason, message, requestId, null);
        }

        public ProtocolFailure(int rpcCode, AppProtocol.AppErrorReason reason, String message, String requestId,
                Throwable cause) {
            super(message, cause);
            this.rpcCode = rpcCode;
            this.reason = Objects.requireNonNull(reason, "reason");
            this.requestId = requestId;
        }

        public int rpcCode() {
            return rpcCode;
        }

        public AppProtocol.AppErrorReason reason() {
            return reason;
        }

        public String requestId() {
            return requestId;
        }
    }
}
