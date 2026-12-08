package io.github.ohyusu.longo.session.codec;

import io.github.ohyusu.longo.api.content.ContentTextCapacity;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.ExactTextEncoding;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.Base64Variants;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;

final class SessionEntryWriter {
    private static final int CONTENT_CAPACITY = 4_194_304;
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(JsonWriteFeature.QUOTE_PROPERTY_NAMES)
        .enable(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
        .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
        .disable(JsonWriteFeature.ESCAPE_FORWARD_SLASHES)
        .disable(JsonWriteFeature.ESCAPE_NON_ASCII)
        .disable(JsonWriteFeature.WRITE_NUMBERS_AS_STRINGS)
        .highestNonEscapedChar(0)
        .build();
    private final JsonGenerator json;
    private final int limit;
    private final boolean[] objects = new boolean[16];
    private final int[] children = new int[16];
    private int depth;
    private long count;

    private SessionEntryWriter(JsonGenerator json, int limit) {
        this.json = json;
        this.limit = limit;
    }

    static byte[] encode(SessionId sessionId, SessionEntry entry, int limit) {
        try {
            SessionEntryWriter measured = new SessionEntryWriter(null, limit);
            measured.entry(sessionId, entry);
            FixedOutput output = new FixedOutput((int) measured.count);
            try (JsonGenerator json = JSON.createGenerator(ObjectWriteContext.empty(), output)) {
                SessionEntryWriter emitted = new SessionEntryWriter(json, limit);
                emitted.entry(sessionId, entry);
                json.flush();
                if (emitted.count != measured.count || output.position != output.bytes.length) {
                    throw failed();
                }
            }
            if (output.position != output.bytes.length) {
                throw failed();
            }
            return output.bytes;
        } catch (SessionEntryCodecException failure) {
            throw new SessionEntryCodecException(failure.reason());
        } catch (JacksonException | IllegalArgumentException ignored) {
            throw failed();
        }
    }

    private void entry(SessionId sessionId, SessionEntry entry) {
        if (entry.sequence() < 1) {
            throw failed();
        }
        start(true);
        field("schema");
        string(SessionEntryCodec.SCHEMA);
        field("sessionId");
        normalized(sessionId.value(), 160);
        field("sequence");
        number(entry.sequence());
        field("runId");
        normalized(entry.runId().value(), 160);
        field("createdAt");
        time(entry.createdAt());
        field("metadata");
        metadata(entry.metadata());
        field("message");
        message(entry.message());
        end();
    }

    private void message(AgentMessage message) {
        boolean tool = message.role() == MessageRole.TOOL;
        if (message.content().size() > 256 || message.toolCalls().size() > 4096
                || (message.role() != MessageRole.ASSISTANT
                && (!message.toolCalls().isEmpty() || message.providerContinuation().isPresent()))
                || tool != message.inResponseTo().isPresent() || tool != message.toolResultPayload().isPresent()
                || tool != message.toolResult().isPresent() || (tool && !message.content().isEmpty())
                || (!tool && message.content().isEmpty() && message.toolCalls().isEmpty())) {
            throw failed();
        }
        start(true);
        field("id");
        normalized(message.id().value(), 160);
        field("role");
        string(message.role().name());
        field("content");
        start(false);
        for (MessageContent part : message.content()) {
            if (part instanceof MessageContent.Text text) {
                textPart(text.value());
            } else {
                if (message.role() == MessageRole.SYSTEM) {
                    throw failed();
                }
                resourcePart(((MessageContent.Resource) part).descriptor());
            }
        }
        end();
        field("toolCalls");
        start(false);
        for (ToolCall call : message.toolCalls()) {
            start(true);
            field("id");
            normalized(call.id().value(), 160);
            field("name");
            normalized(call.toolName(), 128);
            field("inputKind");
            string(call.input() instanceof ToolInput.Json ? "JSON" : "FREE_FORM");
            field("input");
            exact(call.input().raw(), 1_048_576);
            field("metadata");
            metadata(call.metadata());
            end();
        }
        end();
        field("inResponseTo");
        if (message.inResponseTo().isPresent()) {
            normalized(message.inResponseTo().orElseThrow().value(), 160);
        } else {
            nil();
        }
        field("toolResultPayload");
        if (message.toolResultPayload().isPresent()) {
            payload(message.toolResultPayload().orElseThrow());
        } else {
            nil();
        }
        field("providerContinuation");
        if (message.providerContinuation().isPresent()) {
            continuation(message.providerContinuation().orElseThrow());
        } else {
            nil();
        }
        field("toolResult");
        if (message.toolResult().isPresent()) {
            fact(message.toolResult().orElseThrow());
        } else {
            nil();
        }
        field("metadata");
        metadata(message.metadata());
        end();
    }

    private void textPart(String value) {
        start(true);
        field("kind");
        string("TEXT");
        field("text");
        content(value, CONTENT_CAPACITY, false);
        end();
    }

    private void resourcePart(ResourceDescriptor descriptor) {
        start(true);
        field("kind");
        string("RESOURCE");
        field("resourceKind");
        string(
                descriptor instanceof ResourceDescriptor.Embedded
                ? "EMBEDDED"
                : descriptor instanceof ResourceDescriptor.Reference ? "REFERENCE" : "PROVIDEROWNED");
        field("mediaType");
        string(descriptor.mediaType());
        field("name");
        optionalContent(descriptor.name(), 1024);
        if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
            field("data");
            // The current immutable carrier offers only a bounded defensive-copy accessor.
            binary(embedded.data());
        } else if (descriptor instanceof ResourceDescriptor.Reference reference) {
            field("uri");
            exact(reference.uri().toString(), SessionEntryCodec.MAX_ENTRY_BYTES);
            field("expiresAt");
            if (reference.expiresAt().isPresent()) {
                time(reference.expiresAt().orElseThrow());
            } else {
                nil();
            }
        } else {
            ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) descriptor;
            field("providerId");
            content(provider.providerId(), 256, true);
            field("resourceId");
            content(provider.resourceId(), 1024, true);
        }
        end();
    }

    private void payload(ToolResultPayload payload) {
        if (payload.parts().size() > 256 || (payload.parts().isEmpty() && payload.structuredJson().isEmpty())) {
            throw failed();
        }
        start(true);
        field("parts");
        start(false);
        for (ToolResultPayload.Part part : payload.parts()) {
            if (part instanceof ToolResultPayload.Text text) {
                textPart(text.value());
            } else {
                ResourceDescriptor descriptor = ((ToolResultPayload.Resource) part).descriptor();
                if (descriptor instanceof ResourceDescriptor.ProviderOwned) {
                    throw failed();
                }
                resourcePart(descriptor);
            }
        }
        end();
        field("structuredJson");
        optionalContent(payload.structuredJson(), CONTENT_CAPACITY);
        end();
    }

    private void continuation(ProviderContinuation value) {
        start(true);
        field("providerId");
        normalized(value.providerId(), 64);
        field("modelId");
        if (value.modelId().isPresent()) {
            normalized(value.modelId().orElseThrow(), 256);
        } else {
            nil();
        }
        field("protocol");
        normalized(value.protocol(), 128);
        field("payload");
        exact(value.payload(), CONTENT_CAPACITY);
        if (value.routeFingerprint().isPresent()) {
            field("routeFingerprint");
            normalized(value.routeFingerprint().orElseThrow(), 64);
        }
        end();
    }

    private void fact(ToolResultFact value) {
        start(true);
        field("toolName");
        normalized(value.toolName(), 256);
        field("outcome");
        string(value.outcome().name());
        field("admission");
        string(value.admission().name());
        field("disposition");
        string(value.disposition().name());
        field("errorCode");
        exact(value.errorCode(), 128);
        field("admissionCode");
        exact(value.admissionCode(), 128);
        end();
    }

    private void time(Instant value) {
        start(true);
        field("epochSecond");
        number(value.getEpochSecond());
        field("nano");
        number(value.getNano());
        end();
    }

    private void metadata(Map<String, String> values) {
        if (values.size() > 128) {
            throw failed();
        }
        long units = 0;
        for (Map.Entry<String, String> item : values.entrySet()) {
            String key = item.getKey();
            String value = item.getValue();
            if (key.isEmpty() || key.length() > 256 || value.length() > 8192 || !key.equals(key.trim())) {
                throw failed();
            }
            units += (long) key.length() + value.length();
            if (units > 65_536) {
                throw failed();
            }
        }
        // All logical lengths are checked before copying and sorting keys.
        List<Map.Entry<String, String>> sorted = new ArrayList<>(values.entrySet());
        sorted.sort(Map.Entry.comparingByKey());
        start(false);
        for (Map.Entry<String, String> item : sorted) {
            start(true);
            field("key");
            exact(item.getKey(), 256);
            field("value");
            exact(item.getValue(), 8192);
            end();
        }
        end();
    }

    private void normalized(String value, int maxUnits) {
        if (value.isEmpty() || !value.equals(value.trim())) {
            throw failed();
        }
        exact(value, maxUnits);
    }

    private void content(String value, int maximum, boolean nonempty) {
        if (nonempty && value.isEmpty()) {
            throw failed();
        }
        ContentTextCapacity.require(value, maximum);
        exact(value, 2 * maximum);
    }

    private void optionalContent(Optional<String> value, int maximum) {
        if (value.isPresent()) {
            content(value.orElseThrow(), maximum, true);
        } else {
            nil();
        }
    }

    private void exact(String value, int maxUnits) {
        beforeValue();
        if (value.length() > maxUnits) {
            throw failed();
        }
        ensureFits(value.length());
        if (malformed(value)) {
            long base64Length = 4L * ((2L * value.length() + 2L) / 3L);
            add(32L + base64Length);
            if (json != null) {
                String data = ExactTextEncoding
                    .encodeMalformed(value, maxUnits, (int) base64Length)
                    .orElseThrow(SessionEntryWriter::failed);
                json.writeStartObject();
                json.writeStringProperty("encoding", "utf16be");
                json.writeStringProperty("data", data);
                json.writeEndObject();
            }
        } else {
            quoted(value);
            if (json != null) {
                json.writeString(value);
            }
        }
    }

    private static boolean malformed(String value) {
        for (int i = 0; i < value.length(); i++) {
            char unit = value.charAt(i);
            if (Character.isHighSurrogate(unit)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(unit)) {
                return true;
            }
        }
        return false;
    }

    private void binary(byte[] bytes) {
        if (bytes.length > 16_777_216) {
            throw failed();
        }
        beforeValue();
        add(2L + 4L * ((bytes.length + 2L) / 3L));
        if (json != null) {
            json.writeBinary(Base64Variants.MIME_NO_LINEFEEDS, bytes, 0, bytes.length);
        }
    }

    private void string(String value) {
        beforeValue();
        quoted(value);
        if (json != null) {
            json.writeString(value);
        }
    }

    private void quoted(String value) {
        ensureFits((long) value.length() + 2);
        add(2);
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (unit == '"' || unit == '\\' || unit == '\b' || unit == '\f' || unit == '\n' || unit == '\r'
                    || unit == '\t') {
                add(2);
            } else if (unit < 32) {
                add(6);
            } else if (unit < 128) {
                add(1);
            } else if (unit < 2048) {
                add(2);
            } else if (Character.isHighSurrogate(unit)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(++index))) {
                    throw failed();
                }
                add(4);
            } else if (Character.isLowSurrogate(unit)) {
                throw failed();
            } else {
                add(3);
            }
        }
    }

    private void number(long value) {
        beforeValue();
        add(Long.toString(value).length());
        if (json != null) {
            json.writeNumber(value);
        }
    }

    private void nil() {
        beforeValue();
        add(4);
        if (json != null) {
            json.writeNull();
        }
    }

    private void start(boolean object) {
        beforeValue();
        add(1);
        if (depth == objects.length) {
            throw failed();
        }
        objects[depth] = object;
        children[depth++] = 0;
        if (json != null) {
            if (object) {
                json.writeStartObject();
            } else {
                json.writeStartArray();
            }
        }
    }

    private void end() {
        add(1);
        boolean object = objects[--depth];
        if (json != null) {
            if (object) {
                json.writeEndObject();
            } else {
                json.writeEndArray();
            }
        }
    }

    private void field(String name) {
        if (depth == 0 || !objects[depth - 1]) {
            throw failed();
        }
        if (children[depth - 1]++ != 0) {
            add(1);
        }
        quoted(name);
        add(1);
        if (json != null) {
            json.writeName(name);
        }
    }

    private void beforeValue() {
        if (depth > 0 && !objects[depth - 1] && children[depth - 1]++ != 0) {
            add(1);
        }
    }

    private void ensureFits(long amount) {
        if (amount < 0 || amount > limit - count) {
            throw new SessionEntryCodecException(SessionEntryCodecException.Reason.ENTRY_TOO_LARGE);
        }
    }

    private void add(long amount) {
        ensureFits(amount);
        count += amount;
    }

    private static SessionEntryCodecException failed() {
        return new SessionEntryCodecException(SessionEntryCodecException.Reason.ENCODING_FAILURE);
    }

    private static final class FixedOutput extends OutputStream {
        private final byte[] bytes;
        private int position;

        private FixedOutput(int length) {
            bytes = new byte[length];
        }

        @Override
        public void write(int value) {
            if (position == bytes.length) {
                throw failed();
            }
            bytes[position++] = (byte) value;
        }

        @Override
        public void write(byte[] source, int offset, int length) {
            if (offset < 0 || length < 0 || offset > source.length - length || length > bytes.length - position) {
                throw failed();
            }
            System.arraycopy(source, offset, bytes, position, length);
            position += length;
        }
    }
}
