package io.github.ohyusu.longo.api.wire;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * First-party JCS writer for the selected no-number, no-null value domain.
 * This is not a generic object serializer or a raw JSON parser.
 */
final class RestrictedJcs {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final char[] BASE64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private RestrictedJcs() {
    }

    static Value string(String value) {
        return new StringValue(WireScalars.unicode(value, "JSON string", Integer.MAX_VALUE));
    }

    static Value bool(boolean value) {
        return new BooleanValue(value);
    }

    static Value array(List<Value> values) {
        return new ArrayValue(List.copyOf(Objects.requireNonNull(values, "values")));
    }

    static Value object(Map<String, Value> values) {
        Objects.requireNonNull(values, "values");
        List<Map.Entry<String, Value>> entries = new ArrayList<>(values.size());
        for (Map.Entry<String, Value> entry : values.entrySet()) {
            entries.add(Map.entry(WireScalars.unicode(entry.getKey(), "JSON key", Integer.MAX_VALUE),
                    Objects.requireNonNull(entry.getValue(), "value")));
        }
        entries.sort(Map.Entry.comparingByKey());
        return new ObjectValue(List.copyOf(entries));
    }

    /**
     * The immutable source supplies its byte length without making an owned copy.
     */
    static Value base64(int byteLength, Supplier<byte[]> source) {
        if (byteLength < 0) {
            throw new IllegalArgumentException("Base64 input length must not be negative");
        }
        return new Base64Value(byteLength, Objects.requireNonNull(source, "source"));
    }

    static byte[] encode(Value value, int maxBytes) {
        Objects.requireNonNull(value, "value");
        Sink sink = new Sink(maxBytes);
        value.write(sink);
        return sink.output.toByteArray();
    }

    sealed interface Value permits StringValue, BooleanValue, ArrayValue, ObjectValue, Base64Value {
        void write(Sink sink);
    }

    private record StringValue(String value) implements Value {
        @Override
        public void write(Sink sink) {
            sink.string(value);
        }
    }

    private record BooleanValue(boolean value) implements Value {
        @Override
        public void write(Sink sink) {
            sink.ascii(value ? "true" : "false");
        }
    }

    private record ArrayValue(List<Value> values) implements Value {
        @Override
        public void write(Sink sink) {
            sink.enter();
            try {
                sink.octet('[');
                boolean first = true;
                for (Value value : values) {
                    if (!first) {
                        sink.octet(',');
                    }
                    value.write(sink);
                    first = false;
                }
                sink.octet(']');
            } finally {
                sink.leave();
            }
        }
    }

    private record ObjectValue(List<Map.Entry<String, Value>> entries) implements Value {
        @Override
        public void write(Sink sink) {
            sink.enter();
            try {
                sink.octet('{');
                boolean first = true;
                for (Map.Entry<String, Value> entry : entries) {
                    if (!first) {
                        sink.octet(',');
                    }
                    sink.string(entry.getKey());
                    sink.octet(':');
                    entry.getValue().write(sink);
                    first = false;
                }
                sink.octet('}');
            } finally {
                sink.leave();
            }
        }
    }

    private record Base64Value(int byteLength, Supplier<byte[]> source) implements Value {
        @Override
        public void write(Sink sink) {
            long encodedLength = 4L * ((byteLength + 2L) / 3L);
            sink.reserve(encodedLength + 2L);
            byte[] bytes = Objects.requireNonNull(source.get(), "source bytes");
            if (bytes.length != byteLength) {
                throw new IllegalArgumentException("Base64 input length changed");
            }
            sink.octet('"');
            for (int index = 0; index < bytes.length; index += 3) {
                int remaining = bytes.length - index;
                int first = bytes[index] & 0xFF;
                int second = remaining > 1 ? bytes[index + 1] & 0xFF : 0;
                int third = remaining > 2 ? bytes[index + 2] & 0xFF : 0;
                sink.octet(BASE64[first >>> 2]);
                sink.octet(BASE64[(first & 0x03) << 4 | second >>> 4]);
                sink.octet(remaining > 1 ? BASE64[(second & 0x0F) << 2 | third >>> 6] : '=');
                sink.octet(remaining > 2 ? BASE64[third & 0x3F] : '=');
            }
            sink.octet('"');
        }
    }

    private static final class Sink {
        private final int maxBytes;
        private final ByteArrayOutputStream output;
        private int depth;

        private Sink(int maxBytes) {
            if (maxBytes < 0) {
                throw new IllegalArgumentException("maxBytes must not be negative");
            }
            this.maxBytes = maxBytes;
            output = new ByteArrayOutputStream(Math.min(maxBytes, 4_096));
        }

        private void enter() {
            if (depth == 64) {
                throw new IllegalArgumentException("canonical value exceeds its nesting limit");
            }
            depth++;
        }

        private void leave() {
            depth--;
        }

        private void reserve(long bytes) {
            if (bytes > maxBytes - output.size()) {
                throw new IllegalArgumentException("canonical material exceeds its encoded byte limit");
            }
        }

        private void octet(int value) {
            reserve(1);
            output.write(value);
        }

        private void ascii(String value) {
            reserve(value.length());
            for (int index = 0; index < value.length(); index++) {
                output.write(value.charAt(index));
            }
        }

        private void string(String value) {
            octet('"');
            for (int index = 0; index < value.length(); ) {
                int scalar = value.codePointAt(index);
                index += Character.charCount(scalar);
                switch (scalar) {
                    case '"' -> ascii("\\\"");
                    case '\\' -> ascii("\\\\");
                    case '\b' -> ascii("\\b");
                    case '\t' -> ascii("\\t");
                    case '\n' -> ascii("\\n");
                    case '\f' -> ascii("\\f");
                    case '\r' -> ascii("\\r");
                    default -> {
                        if (scalar < 0x20) {
                            ascii("\\u00");
                            octet(HEX[scalar >>> 4]);
                            octet(HEX[scalar & 0x0F]);
                        } else {
                            utf8(scalar);
                        }
                    }
                }
            }
            octet('"');
        }

        private void utf8(int scalar) {
            if (scalar < 0x80) {
                octet(scalar);
            } else if (scalar < 0x800) {
                reserve(2);
                output.write(0xC0 | scalar >>> 6);
                output.write(0x80 | scalar & 0x3F);
            } else if (scalar < 0x10000) {
                reserve(3);
                output.write(0xE0 | scalar >>> 12);
                output.write(0x80 | scalar >>> 6 & 0x3F);
                output.write(0x80 | scalar & 0x3F);
            } else {
                reserve(4);
                output.write(0xF0 | scalar >>> 18);
                output.write(0x80 | scalar >>> 12 & 0x3F);
                output.write(0x80 | scalar >>> 6 & 0x3F);
                output.write(0x80 | scalar & 0x3F);
            }
        }
    }
}
