package io.github.ohyusu.longo.protocol.json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonFactoryBuilder;
import tools.jackson.core.json.JsonReadFeature;

/**
 * Bounded strict UTF-8 JSON reading before version-specific interpretation.
 *
 * <p>This is an unstable first-party implementation, not a supported extension
 * contract. It performs no network access, canonical encoding, authorization,
 * profile selection or command admission. Memory is proportional to the input
 * bytes and syntax nodes; the transport byte cap is not a heap cap.</p>
 */
public final class StrictJsonReader {
    /**
     * Largest supported explicit transport byte cap.
     */
    public static final int MAX_SUPPORTED_BYTES = 16 * 1024 * 1024;
    /**
     * Largest container nesting depth, counting the root object as one.
     */
    public static final int MAX_DEPTH = 64;
    private static final int READ_BUFFER_BYTES = 8192;

    private StrictJsonReader() {
    }

    /**
     * Reads a defensive snapshot of one complete JSON object.
     *
     * @param utf8 exact transport bytes
     * @param maxBytes explicit positive byte cap, at most {@link #MAX_SUPPORTED_BYTES}
     * @return immutable syntax values and exact original bytes
     * @throws WireDecodeException when the byte or strict syntax contract is violated
     * @throws IllegalArgumentException when the cap is outside the supported range
     */
    public static RawJsonDocument read(byte[] utf8, int maxBytes) {
        checkLimit(maxBytes);
        Objects.requireNonNull(utf8, "utf8");
        if (utf8.length > maxBytes) {
            throw failure(WireDecodeException.Reason.BYTE_LIMIT);
        }
        return parse(utf8.clone(), maxBytes);
    }

    /**
     * Reads a bounded, already framed body without closing its borrowed stream.
     *
     * <p>At most {@code maxBytes + 1} bytes are consumed. EOF is required to
     * establish the end of an input within the cap. A zero-progress bulk read
     * falls back to one single-byte read. I/O failures have a fixed message and
     * no original cause. If the thread is interrupted on entry, that flag is
     * restored on every exit, including when the borrowed stream clears it.
     * An initially clear flag is not set based on the exception type, and a
     * flag newly set by the source is not cleared.</p>
     *
     * @param source borrowed stream containing this complete framed body
     * @param maxBytes explicit positive byte cap, at most {@link #MAX_SUPPORTED_BYTES}
     * @return immutable syntax values and exact original bytes
     * @throws IOException when reading the body fails
     * @throws WireDecodeException when the byte or strict syntax contract is violated
     * @throws IllegalArgumentException when the cap is outside the supported range
     */
    public static RawJsonDocument read(InputStream source, int maxBytes) throws IOException {
        boolean interruptedOnEntry = Thread.currentThread().isInterrupted();
        try {
            checkLimit(maxBytes);
            Objects.requireNonNull(source, "source");
            ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(READ_BUFFER_BYTES, maxBytes));
            byte[] buffer = new byte[Math.min(READ_BUFFER_BYTES, maxBytes + 1)];
            int count = 0;
            while (true) {
                int requested = Math.min(buffer.length, maxBytes + 1 - count);
                int read = source.read(buffer, 0, requested);
                if (read == -1) {
                    break;
                }
                if (read == 0) {
                    int next = source.read();
                    if (next == -1) {
                        break;
                    }
                    if (++count > maxBytes) {
                        throw failure(WireDecodeException.Reason.BYTE_LIMIT);
                    }
                    output.write(next);
                } else {
                    count += read;
                    if (count > maxBytes) {
                        throw failure(WireDecodeException.Reason.BYTE_LIMIT);
                    }
                    output.write(buffer, 0, read);
                }
            }
            return parse(output.toByteArray(), maxBytes);
        } catch (IOException ignored) {
            throw new IOException("JSON input could not be read", null);
        } finally {
            if (interruptedOnEntry) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Validates one complete JSON value without constructing a syntax tree.
     *
     * <p>Any JSON root is allowed. The original text is neither normalized nor
     * rewritten, and numbers are checked as syntax without numeric conversion.
     * The explicit cap counts the strict UTF-8 bytes of the supplied text,
     * including whitespace. Every property name and string value is decoded
     * and checked for paired Unicode surrogates. Container depth starts at one
     * for the first object or array.</p>
     *
     * @param json exact original JSON text
     * @param maxBytes explicit positive UTF-8 byte cap, at most {@link #MAX_SUPPORTED_BYTES}
     * @throws WireDecodeException when the byte or strict syntax contract is violated
     * @throws IllegalArgumentException when the cap is outside the supported range
     * @throws NullPointerException when the text is null
     */
    public static void validateValue(String json, int maxBytes) {
        checkLimit(maxBytes);
        Objects.requireNonNull(json, "json");
        checkTextBytes(json, maxBytes);
        if (!json.isEmpty() && json.charAt(0) == '\ufeff') {
            throw failure(WireDecodeException.Reason.BOM);
        }
        try (JsonParser parser = factory(maxBytes).createParser(ObjectReadContext.empty(), json)) {
            validateValueTokens(parser);
        } catch (WireDecodeException failure) {
            throw failure(failure.reason());
        } catch (StreamConstraintsException ignored) {
            // All other configured limits cover the entire already bounded text.
            throw failure(WireDecodeException.Reason.DEPTH_LIMIT);
        } catch (JacksonException ignored) {
            throw failure(WireDecodeException.Reason.INVALID_JSON);
        }
    }

    private static void checkTextBytes(String text, int maxBytes) {
        long bytes = 0;
        for (int index = 0; index < text.length(); index++) {
            char unit = text.charAt(index);
            if (Character.isHighSurrogate(unit)) {
                if (++index >= text.length() || !Character.isLowSurrogate(text.charAt(index))) {
                    throw failure(WireDecodeException.Reason.INVALID_JSON);
                }
                bytes += 4;
            } else if (Character.isLowSurrogate(unit)) {
                throw failure(WireDecodeException.Reason.INVALID_JSON);
            } else {
                bytes += unit <= 0x7f ? 1 : unit <= 0x7ff ? 2 : 3;
            }
            if (bytes > maxBytes) {
                throw failure(WireDecodeException.Reason.BYTE_LIMIT);
            }
        }
    }

    private static void validateValueTokens(JsonParser parser) {
        JsonToken token = parser.nextToken();
        if (token == null) {
            throw failure(WireDecodeException.Reason.INVALID_JSON);
        }
        int depth = 0;
        while (true) {
            switch (token) {
                case START_OBJECT, START_ARRAY -> checkDepth(++depth);
                case END_OBJECT, END_ARRAY -> {
                    if (depth == 0) {
                        throw failure(WireDecodeException.Reason.INVALID_JSON);
                    }
                    depth--;
                }
                case PROPERTY_NAME -> {
                    if (depth == 0) {
                        throw failure(WireDecodeException.Reason.INVALID_JSON);
                    }
                    unicode(parser.currentName());
                }
                case VALUE_STRING -> unicode(parser.getString());
                case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> parser.getString();
                case VALUE_TRUE, VALUE_FALSE, VALUE_NULL -> {
                    // No decoded text or numeric conversion is needed.
                }
                default -> throw failure(WireDecodeException.Reason.INVALID_JSON);
            }
            if (depth == 0) {
                if (parser.nextToken() != null) {
                    throw failure(WireDecodeException.Reason.INVALID_JSON);
                }
                return;
            }
            token = parser.nextToken();
            if (token == null) {
                throw failure(WireDecodeException.Reason.INVALID_JSON);
            }
        }
    }

    private static void checkLimit(int maxBytes) {
        if (maxBytes < 1 || maxBytes > MAX_SUPPORTED_BYTES) {
            throw new IllegalArgumentException("maxBytes is outside the supported range");
        }
    }

    private static RawJsonDocument parse(byte[] bytes, int maxBytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xef && (bytes[1] & 0xff) == 0xbb && (bytes[2] & 0xff) == 0xbf) {
            throw failure(WireDecodeException.Reason.BOM);
        }
        String text;
        try {
            text = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException ignored) {
            throw failure(WireDecodeException.Reason.INVALID_UTF8);
        }
        // Character input prevents charset autodetection from accepting other encodings.
        try (JsonParser parser = factory(maxBytes).createParser(ObjectReadContext.empty(), text)) {
            JsonToken first = parser.nextToken();
            if (first == null) {
                throw failure(WireDecodeException.Reason.INVALID_JSON);
            }
            if (first != JsonToken.START_OBJECT) {
                throw failure(WireDecodeException.Reason.ROOT_NOT_OBJECT);
            }
            RawJsonValue.ObjectValue root = readObject(parser, 1);
            if (parser.nextToken() != null) {
                throw failure(WireDecodeException.Reason.INVALID_JSON);
            }
            return new RawJsonDocument(root, bytes);
        } catch (WireDecodeException failure) {
            // Do not retain any suppressed exception from closing the parser.
            throw failure(failure.reason());
        } catch (StreamConstraintsException ignored) {
            // Every other configured constraint is at least the entire bounded input.
            // Only nesting can exceed its configured limit for this strict UTF-8 source.
            throw failure(WireDecodeException.Reason.DEPTH_LIMIT);
        } catch (JacksonException ignored) {
            throw failure(WireDecodeException.Reason.INVALID_JSON);
        }
    }

    private static JsonFactory factory(int maxBytes) {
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
                .maxNestingDepth(MAX_DEPTH)
                .maxDocumentLength(maxBytes)
                .maxTokenCount((long) maxBytes + 1)
                .maxNumberLength(maxBytes)
                .maxStringLength(maxBytes)
                .maxNameLength(maxBytes)
                .build());
        for (JsonReadFeature feature : JsonReadFeature.values()) {
            builder.disable(feature);
        }
        return builder.build();
    }

    private static RawJsonValue.ObjectValue readObject(JsonParser parser, int depth) {
        checkDepth(depth);
        Map<String, RawJsonValue> members = new LinkedHashMap<>();
        while (true) {
            JsonToken token = parser.nextToken();
            if (token == JsonToken.END_OBJECT) {
                return new RawJsonValue.ObjectValue(members);
            }
            if (token != JsonToken.PROPERTY_NAME) {
                throw failure(WireDecodeException.Reason.INVALID_JSON);
            }
            String name = unicode(parser.currentName());
            if (members.containsKey(name)) {
                throw failure(WireDecodeException.Reason.INVALID_JSON);
            }
            RawJsonValue value = readValue(parser, parser.nextToken(), depth);
            members.put(name, value);
        }
    }

    private static RawJsonValue.ArrayValue readArray(JsonParser parser, int depth) {
        checkDepth(depth);
        List<RawJsonValue> elements = new ArrayList<>();
        while (true) {
            JsonToken token = parser.nextToken();
            if (token == JsonToken.END_ARRAY) {
                return new RawJsonValue.ArrayValue(elements);
            }
            elements.add(readValue(parser, token, depth));
        }
    }

    private static RawJsonValue readValue(JsonParser parser, JsonToken token, int parentDepth) {
        if (token == null) {
            throw failure(WireDecodeException.Reason.INVALID_JSON);
        }
        return switch (token) {
            case START_OBJECT -> readObject(parser, parentDepth + 1);
            case START_ARRAY -> readArray(parser, parentDepth + 1);
            case VALUE_STRING -> new RawJsonValue.StringValue(unicode(parser.getString()));
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> new RawJsonValue.NumberValue(parser.getString());
            case VALUE_TRUE -> new RawJsonValue.BooleanValue(true);
            case VALUE_FALSE -> new RawJsonValue.BooleanValue(false);
            case VALUE_NULL -> RawJsonValue.NullValue.INSTANCE;
            default -> throw failure(WireDecodeException.Reason.INVALID_JSON);
        };
    }

    private static void checkDepth(int depth) {
        if (depth > MAX_DEPTH) {
            throw failure(WireDecodeException.Reason.DEPTH_LIMIT);
        }
    }

    private static String unicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char unit = value.charAt(i);
            if (Character.isHighSurrogate(unit)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                    throw failure(WireDecodeException.Reason.INVALID_JSON);
                }
            } else if (Character.isLowSurrogate(unit)) {
                throw failure(WireDecodeException.Reason.INVALID_JSON);
            }
        }
        return value;
    }

    private static WireDecodeException failure(WireDecodeException.Reason reason) {
        return new WireDecodeException(reason);
    }
}
