package io.github.ohyusu.longo.session.codec;

import io.github.ohyusu.longo.api.content.ContentTextCapacity;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.ExactTextEncoding;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.core.json.JsonReadFeature;

final class SessionEntryReader {
    private static final int CONTENT_CAPACITY = 4_194_304;
    private static final int MAX_BINARY_BASE64 = 22_369_624;
    private static final JsonFactory JSON = factory();
    private final JsonParser parser;
    private final boolean construct;
    private boolean carrierGap;

    private SessionEntryReader(JsonParser parser, boolean construct) {
        this.parser = parser;
        this.construct = construct;
    }

    static SessionEntry decode(SessionId expectedSessionId, byte[] bytes) {
        utf8(bytes);
        ReadResult checked = walk(bytes, false);
        if (!checked.sessionId.equals(expectedSessionId.value())) {
            throw failure(SessionEntryCodecException.Reason.SESSION_MISMATCH);
        }
        if (checked.carrierGap) {
            throw failure(SessionEntryCodecException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE);
        }
        return walk(bytes, true).entry;
    }

    private static ReadResult walk(byte[] bytes, boolean construct) {
        try (Reader source = new InputStreamReader(new ByteArrayInputStream(bytes),
                StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT));
                JsonParser parser = JSON.createParser(ObjectReadContext.empty(), source)) {
            parser.nextToken();
            SessionEntryReader reader = new SessionEntryReader(parser, construct);
            ReadResult result = reader.entry();
            if (parser.nextToken() != null) {
                throw invalid();
            }
            return result;
        } catch (SessionEntryCodecException failure) {
            throw failure(failure.reason());
        } catch (JacksonException | IOException ignored) {
            throw invalid();
        } catch (IllegalArgumentException | DateTimeException ignored) {
            throw failure(
                    construct
                    ? SessionEntryCodecException.Reason.ENCODING_FAILURE
                    : SessionEntryCodecException.Reason.INVALID_RETAINED_ENTRY);
        }
    }

    private ReadResult entry() {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        String sessionId = null;
        String runId = null;
        long sequence = 0;
        Instant createdAt = null;
        Map<String, String> metadata = null;
        AgentMessage message = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String name = property();
            switch (name) {
                case "schema" -> {
                    fields = mark(fields, 1);
                    String schema = plain(SessionEntryCodec.MAX_ENTRY_BYTES);
                    if (!SessionEntryCodec.SCHEMA.equals(schema)) {
                        throw failure(SessionEntryCodecException.Reason.UNSUPPORTED_SCHEMA);
                    }
                }
                case "sessionId" -> {
                    fields = mark(fields, 2);
                    sessionId = normalized(160);
                }
                case "sequence" -> {
                    fields = mark(fields, 4);
                    sequence = integer();
                    if (sequence < 1) {
                        throw invalid();
                    }
                }
                case "runId" -> {
                    fields = mark(fields, 8);
                    runId = normalized(160);
                }
                case "createdAt" -> {
                    fields = mark(fields, 16);
                    createdAt = time();
                }
                case "metadata" -> {
                    fields = mark(fields, 32);
                    metadata = metadata();
                }
                case "message" -> {
                    fields = mark(fields, 64);
                    message = message();
                }
                default -> throw invalid();
            }
        }
        require(fields == 127);
        SessionEntry entry =
                construct ? new SessionEntry(sequence, RunId.of(runId), message, createdAt, metadata) : null;
        return new ReadResult(sessionId, entry, carrierGap);
    }

    private AgentMessage message() {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        String id = null;
        MessageRole role = null;
        Parts content = null;
        Calls calls = null;
        String inResponseTo = null;
        boolean hasPayload = false;
        ToolResultPayload payload = null;
        boolean hasContinuation = false;
        ProviderContinuation continuation = null;
        boolean hasFact = false;
        ToolResultFact fact = null;
        Map<String, String> metadata = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String name = property();
            switch (name) {
                case "id" -> {
                    fields = mark(fields, 1);
                    id = normalized(160);
                }
                case "role" -> {
                    fields = mark(fields, 2);
                    role = enumeration(MessageRole.class);
                }
                case "content" -> {
                    fields = mark(fields, 4);
                    content = parts(false);
                }
                case "toolCalls" -> {
                    fields = mark(fields, 8);
                    calls = calls();
                }
                case "inResponseTo" -> {
                    fields = mark(fields, 16);
                    if (!isNull()) {
                        inResponseTo = normalized(160);
                    }
                }
                case "toolResultPayload" -> {
                    fields = mark(fields, 32);
                    hasPayload = !isNull();
                    if (hasPayload) {
                        payload = payload();
                    }
                }
                case "providerContinuation" -> {
                    fields = mark(fields, 64);
                    hasContinuation = !isNull();
                    if (hasContinuation) {
                        continuation = continuation();
                    }
                }
                case "toolResult" -> {
                    fields = mark(fields, 128);
                    hasFact = !isNull();
                    if (hasFact) {
                        fact = fact();
                    }
                }
                case "metadata" -> {
                    fields = mark(fields, 256);
                    metadata = metadata();
                }
                default -> throw invalid();
            }
        }
        require(fields == 511);
        boolean tool = role == MessageRole.TOOL;
        require(tool == (inResponseTo != null) && tool == hasPayload && tool == hasFact);
        require(role == MessageRole.ASSISTANT || (calls.count == 0 && !hasContinuation));
        require(role != MessageRole.SYSTEM || content.textOnly);
        require(tool ? content.count == 0 : content.count > 0 || calls.count > 0);
        if (!construct) {
            return null;
        }
        AgentMessage.Builder builder = AgentMessage
            .builder(MessageId.of(id), role)
            .content(content.messageParts)
            .toolCalls(calls.values)
            .metadata(metadata);
        if (inResponseTo != null) {
            builder.inResponseTo(ToolCallId.of(inResponseTo));
        }
        if (hasPayload) {
            builder.toolResultPayload(payload);
        }
        if (hasContinuation) {
            builder.providerContinuation(continuation);
        }
        if (hasFact) {
            builder.toolResult(fact);
        }
        return builder.build();
    }

    private Parts parts(boolean tool) {
        expect(JsonToken.START_ARRAY);
        int count = 0;
        boolean textOnly = true;
        List<MessageContent> messageParts = construct && !tool ? new ArrayList<>() : null;
        List<ToolResultPayload.Part> toolParts = construct && tool ? new ArrayList<>() : null;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            require(++count <= 256);
            // Always visit the next part even after a resource or a carrier gap.
            boolean text = part(tool, messageParts, toolParts);
            textOnly &= text;
        }
        return new Parts(count, textOnly, messageParts, toolParts);
    }

    private boolean part(boolean tool, List<MessageContent> messageParts, List<ToolResultPayload.Part> toolParts) {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        String kind = null;
        String text = null;
        String resourceKind = null;
        String mediaType = null;
        String name = null;
        String data = null;
        URI uri = null;
        Instant expiresAt = null;
        String providerId = null;
        String resourceId = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = property();
            switch (field) {
                case "kind" -> {
                    fields = mark(fields, 1);
                    kind = plain(32);
                }
                case "text" -> {
                    fields = mark(fields, 2);
                    text = content(CONTENT_CAPACITY, false, false);
                }
                case "resourceKind" -> {
                    fields = mark(fields, 4);
                    resourceKind = plain(32);
                }
                case "mediaType" -> {
                    fields = mark(fields, 8);
                    mediaType = plain(256);
                    require(mediaType.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+"));
                }
                case "name" -> {
                    fields = mark(fields, 16);
                    if (!isNull()) {
                        name = content(1024, true, true);
                    }
                }
                case "data" -> {
                    fields = mark(fields, 32);
                    data = plain(MAX_BINARY_BASE64);
                    binaryLength(data);
                }
                case "uri" -> {
                    fields = mark(fields, 64);
                    String raw = exact(SessionEntryCodec.MAX_ENTRY_BYTES);
                    uri = URI.create(raw);
                    require(uri.isAbsolute() && uri.toString().equals(raw));
                }
                case "expiresAt" -> {
                    fields = mark(fields, 128);
                    if (!isNull()) {
                        expiresAt = time();
                    }
                }
                case "providerId" -> {
                    fields = mark(fields, 256);
                    providerId = content(256, true, false);
                }
                case "resourceId" -> {
                    fields = mark(fields, 512);
                    resourceId = content(1024, true, false);
                }
                default -> throw invalid();
            }
        }
        if ("TEXT".equals(kind)) {
            require(fields == 3);
            if (construct) {
                if (tool) {
                    toolParts.add(new ToolResultPayload.Text(text));
                } else {
                    messageParts.add(new MessageContent.Text(text));
                }
            }
            return true;
        }
        require("RESOURCE".equals(kind));
        ResourceDescriptor descriptor = null;
        if ("EMBEDDED".equals(resourceKind)) {
            require(fields == (1 | 4 | 8 | 16 | 32));
            if (construct) {
                descriptor = ResourceDescriptor.embedded(mediaType, Base64.getDecoder().decode(data),
                        Optional.ofNullable(name));
            }
        } else if ("REFERENCE".equals(resourceKind)) {
            require(fields == (1 | 4 | 8 | 16 | 64 | 128));
            if (construct) {
                descriptor = new ResourceDescriptor.Reference(uri, mediaType, Optional.ofNullable(expiresAt),
                        Optional.ofNullable(name));
            }
        } else if ("PROVIDEROWNED".equals(resourceKind)) {
            require(fields == (1 | 4 | 8 | 16 | 256 | 512) && !tool);
            if (construct) {
                descriptor = new ResourceDescriptor.ProviderOwned(providerId, resourceId, mediaType,
                        Optional.ofNullable(name));
            }
        } else {
            throw invalid();
        }
        if (construct) {
            if (tool) {
                toolParts.add(new ToolResultPayload.Resource(descriptor));
            } else {
                messageParts.add(new MessageContent.Resource(descriptor));
            }
        }
        return false;
    }

    private Calls calls() {
        expect(JsonToken.START_ARRAY);
        int count = 0;
        List<ToolCall> values = construct ? new ArrayList<>() : null;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            require(++count <= 4096);
            ToolCall call = call();
            if (construct) {
                values.add(call);
            }
        }
        return new Calls(count, values);
    }

    private ToolCall call() {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        String id = null;
        String name = null;
        String inputKind = null;
        String input = null;
        Map<String, String> metadata = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = property();
            switch (field) {
                case "id" -> {
                    fields = mark(fields, 1);
                    id = normalized(160);
                }
                case "name" -> {
                    fields = mark(fields, 2);
                    name = normalized(128);
                }
                case "inputKind" -> {
                    fields = mark(fields, 4);
                    inputKind = plain(32);
                }
                case "input" -> {
                    fields = mark(fields, 8);
                    input = exact(1_048_576);
                }
                case "metadata" -> {
                    fields = mark(fields, 16);
                    metadata = metadata();
                }
                default -> throw invalid();
            }
        }
        require(fields == 31 && ("JSON".equals(inputKind) || "FREE_FORM".equals(inputKind)));
        if (!construct) {
            return null;
        }
        ToolInput value = "JSON".equals(inputKind) ? ToolInput.json(input) : ToolInput.freeForm(input);
        return ToolCall.of(ToolCallId.of(id), name, value, metadata);
    }

    private ToolResultPayload payload() {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        Parts parts = null;
        String structuredJson = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = property();
            switch (field) {
                case "parts" -> {
                    fields = mark(fields, 1);
                    parts = parts(true);
                }
                case "structuredJson" -> {
                    fields = mark(fields, 2);
                    if (!isNull()) {
                        structuredJson = content(CONTENT_CAPACITY, true, true);
                    }
                }
                default -> throw invalid();
            }
        }
        require(fields == 3);
        require(parts.count > 0 || structuredJson != null);
        return construct ? ToolResultPayload.of(parts.toolParts, Optional.ofNullable(structuredJson)) : null;
    }

    private ProviderContinuation continuation() {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        String providerId = null;
        String modelId = null;
        String protocol = null;
        String payload = null;
        String routeFingerprint = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = property();
            switch (field) {
                case "providerId" -> {
                    fields = mark(fields, 1);
                    providerId = normalized(64);
                }
                case "modelId" -> {
                    fields = mark(fields, 2);
                    if (!isNull()) {
                        modelId = normalized(256);
                    }
                }
                case "protocol" -> {
                    fields = mark(fields, 4);
                    protocol = normalized(128);
                }
                case "payload" -> {
                    fields = mark(fields, 8);
                    payload = exact(CONTENT_CAPACITY);
                }
                case "routeFingerprint" -> {
                    fields = mark(fields, 16);
                    routeFingerprint = normalized(64);
                    require(routeFingerprint.matches("[a-f0-9]{64}"));
                }
                default -> throw invalid();
            }
        }
        require(fields == 15 || (fields == 31 && modelId != null));
        return construct ? new ProviderContinuation(providerId, Optional.ofNullable(modelId), protocol, payload,
                Optional.ofNullable(routeFingerprint)) : null;
    }

    private ToolResultFact fact() {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        String toolName = null;
        ToolResult.Outcome outcome = null;
        ToolResult.ResultAdmission admission = null;
        ToolResult.Disposition disposition = null;
        String errorCode = null;
        String admissionCode = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = property();
            switch (field) {
                case "toolName" -> {
                    fields = mark(fields, 1);
                    toolName = normalized(256);
                }
                case "outcome" -> {
                    fields = mark(fields, 2);
                    outcome = enumeration(ToolResult.Outcome.class);
                }
                case "admission" -> {
                    fields = mark(fields, 4);
                    admission = enumeration(ToolResult.ResultAdmission.class);
                }
                case "disposition" -> {
                    fields = mark(fields, 8);
                    disposition = enumeration(ToolResult.Disposition.class);
                }
                case "errorCode" -> {
                    fields = mark(fields, 16);
                    errorCode = exact(128);
                }
                case "admissionCode" -> {
                    fields = mark(fields, 32);
                    admissionCode = exact(128);
                }
                default -> throw invalid();
            }
        }
        require(fields == 63);
        boolean succeeded = outcome == ToolResult.Outcome.SUCCEEDED;
        boolean rejected = admission == ToolResult.ResultAdmission.REJECTED;
        require(succeeded ? errorCode.isEmpty() : !errorCode.isBlank());
        require(succeeded || admission == ToolResult.ResultAdmission.NOT_APPLICABLE);
        require(rejected ? !admissionCode.isBlank() : admissionCode.isEmpty());
        require(!rejected || disposition == ToolResult.Disposition.STOP);
        require(outcome != ToolResult.Outcome.UNKNOWN || disposition == ToolResult.Disposition.STOP);
        return construct
                ? new ToolResultFact(toolName, outcome, admission, disposition, errorCode, admissionCode)
                : null;
    }

    private Map<String, String> metadata() {
        expect(JsonToken.START_ARRAY);
        int count = 0;
        long units = 0;
        Set<String> keys = new HashSet<>();
        Map<String, String> values = construct ? new LinkedHashMap<>() : null;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            require(++count <= 128);
            expect(JsonToken.START_OBJECT);
            int fields = 0;
            String key = null;
            String value = null;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = property();
                switch (field) {
                    case "key" -> {
                        fields = mark(fields, 1);
                        key = normalized(256);
                    }
                    case "value" -> {
                        fields = mark(fields, 2);
                        value = exact(8192);
                    }
                    default -> throw invalid();
                }
            }
            require(fields == 3);
            units += (long) key.length() + value.length();
            require(units <= 65_536);
            // Logical length is bounded before hashing or copying a decoded key.
            require(keys.add(key));
            if (construct) {
                values.put(key, value);
            }
        }
        return construct ? Map.copyOf(values) : null;
    }

    private Instant time() {
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        long epochSecond = 0;
        long nano = 0;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = property();
            switch (field) {
                case "epochSecond" -> {
                    fields = mark(fields, 1);
                    epochSecond = integer();
                }
                case "nano" -> {
                    fields = mark(fields, 2);
                    nano = integer();
                }
                default -> throw invalid();
            }
        }
        require(fields == 3 && nano >= 0 && nano <= 999_999_999);
        require(epochSecond >= Instant.MIN.getEpochSecond() && epochSecond <= Instant.MAX.getEpochSecond());
        return Instant.ofEpochSecond(epochSecond, nano);
    }

    private String normalized(int maxUnits) {
        String value = exact(maxUnits);
        require(!value.isEmpty() && value.equals(value.trim()));
        return value;
    }

    private String content(int maxCapacity, boolean nonempty, boolean oldRejectsBlank) {
        String value = exact(2 * maxCapacity);
        ContentTextCapacity.require(value, maxCapacity);
        require(!nonempty || !value.isEmpty());
        carrierGap |= value.length() > maxCapacity;
        if (oldRejectsBlank) {
            carrierGap |= value.trim().isEmpty();
        }
        return value;
    }

    private String exact(int maxUnits) {
        if (parser.currentToken() == JsonToken.VALUE_STRING) {
            return plain(maxUnits);
        }
        expect(JsonToken.START_OBJECT);
        int fields = 0;
        String encoding = null;
        String data = null;
        int maxBase64 = (int) Math.min(SessionEntryCodec.MAX_ENTRY_BYTES, 4L * ((2L * maxUnits + 2L) / 3L));
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = property();
            switch (field) {
                case "encoding" -> {
                    fields = mark(fields, 1);
                    encoding = plain(8);
                }
                case "data" -> {
                    fields = mark(fields, 2);
                    data = plain(maxBase64);
                }
                default -> throw invalid();
            }
        }
        require(fields == 3);
        return ExactTextEncoding.decodeMalformed(encoding, data, maxUnits, maxBase64);
    }

    private String plain(int maxUnits) {
        expect(JsonToken.VALUE_STRING);
        return ExactTextEncoding.decodePlain(parser.getString(), maxUnits);
    }

    private <E extends Enum<E>> E enumeration(Class<E> type) {
        return Enum.valueOf(type, plain(32));
    }

    private long integer() {
        expect(JsonToken.VALUE_NUMBER_INT);
        String value = parser.getString();
        require(!value.isEmpty() && value.length() <= 20);
        int first = value.charAt(0) == '-' ? 1 : 0;
        require(first < value.length());
        if (value.charAt(first) == '0') {
            require(first == 0 && value.length() == 1);
        } else {
            require(value.charAt(first) >= '1' && value.charAt(first) <= '9');
            for (int index = first + 1; index < value.length(); index++) {
                char digit = value.charAt(index);
                require(digit >= '0' && digit <= '9');
            }
        }
        return Long.parseLong(value);
    }

    private String property() {
        expect(JsonToken.PROPERTY_NAME);
        String name = ExactTextEncoding.decodePlain(parser.currentName(), 32);
        require(parser.nextToken() != null);
        return name;
    }

    private boolean isNull() {
        return parser.currentToken() == JsonToken.VALUE_NULL;
    }

    private void expect(JsonToken token) {
        require(parser.currentToken() == token);
    }

    private static int mark(int fields, int bit) {
        require((fields & bit) == 0);
        return fields | bit;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw invalid();
        }
    }

    private static int binaryLength(String data) {
        int length = data.length();
        require(length <= MAX_BINARY_BASE64 && length % 4 == 0);
        int padding = length > 0 && data.charAt(length - 1) == '=' ? 1 : 0;
        if (padding == 1 && data.charAt(length - 2) == '=') {
            padding = 2;
        }
        long bytes = 3L * (length / 4L) - padding;
        require(bytes <= 16_777_216);
        int body = length - padding;
        for (int index = 0; index < body; index++) {
            require(base64Value(data.charAt(index)) >= 0);
        }
        if (padding > 0) {
            require((base64Value(data.charAt(body - 1)) & (padding == 2 ? 15 : 3)) == 0);
        }
        return (int) bytes;
    }

    private static int base64Value(char value) {
        if (value >= 'A' && value <= 'Z') {
            return value - 'A';
        }
        if (value >= 'a' && value <= 'z') {
            return value - 'a' + 26;
        }
        if (value >= '0' && value <= '9') {
            return value - '0' + 52;
        }
        if (value == '+') {
            return 62;
        }
        return value == '/' ? 63 : -1;
    }

    private static void utf8(byte[] bytes) {
        require(bytes.length != 0);
        require(bytes.length < 3 || (bytes[0] & 255) != 0xef || (bytes[1] & 255) != 0xbb || (bytes[2] & 255) != 0xbf);
        for (int index = 0; index < bytes.length; index++) {
            int first = bytes[index] & 255;
            if (first < 128) {
                continue;
            }
            int continuation;
            int minimumSecond = 128;
            int maximumSecond = 191;
            if (first >= 194 && first <= 223) {
                continuation = 1;
            } else if (first >= 224 && first <= 239) {
                continuation = 2;
                if (first == 224) {
                    minimumSecond = 160;
                }
                if (first == 237) {
                    maximumSecond = 159;
                }
            } else if (first >= 240 && first <= 244) {
                continuation = 3;
                if (first == 240) {
                    minimumSecond = 144;
                }
                if (first == 244) {
                    maximumSecond = 143;
                }
            } else {
                throw invalid();
            }
            require(index + continuation < bytes.length);
            int second = bytes[++index] & 255;
            require(second >= minimumSecond && second <= maximumSecond);
            for (int step = 1; step < continuation; step++) {
                int next = bytes[++index] & 255;
                require(next >= 128 && next <= 191);
            }
        }
    }

    private static JsonFactory factory() {
        JsonFactoryBuilder builder = JsonFactory
            .builder()
            .disable(TokenStreamFactory.Feature.INTERN_PROPERTY_NAMES)
            .disable(TokenStreamFactory.Feature.CANONICALIZE_PROPERTY_NAMES)
            .disable(TokenStreamFactory.Feature.CHARSET_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints
                .builder()
                .maxNestingDepth(16)
                .maxDocumentLength(SessionEntryCodec.MAX_ENTRY_BYTES)
                .maxTokenCount((long) SessionEntryCodec.MAX_ENTRY_BYTES + 1)
                .maxNumberLength(20)
                .maxStringLength(SessionEntryCodec.MAX_ENTRY_BYTES)
                .maxNameLength(32)
                .build());
        for (JsonReadFeature feature : JsonReadFeature.values()) {
            builder.disable(feature);
        }
        return builder.build();
    }

    private static SessionEntryCodecException invalid() {
        return failure(SessionEntryCodecException.Reason.INVALID_RETAINED_ENTRY);
    }

    private static SessionEntryCodecException failure(SessionEntryCodecException.Reason reason) {
        return new SessionEntryCodecException(reason);
    }

    private record ReadResult(String sessionId, SessionEntry entry, boolean carrierGap) {}

    private record Parts(int count, boolean textOnly, List<MessageContent> messageParts,
            List<ToolResultPayload.Part> toolParts) {}

    private record Calls(int count, List<ToolCall> values) {}
}
