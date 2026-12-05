package example.protocolconsumer;

import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Exercises the actual staged reader, not a supported Protocol extension API. */
public final class ProtocolConsumer {
    public static void main(String[] args) throws Exception {
        byte[] input = " {\"number\":1.00e+2,\"text\":\"\\u0061\"} ".getBytes(StandardCharsets.UTF_8);
        byte[] original = input.clone();
        var document = StrictJsonReader.read(new ByteArrayInputStream(input), input.length);
        require(document.byteLength() == original.length && Arrays.equals(document.bytes(), original),
                "Transport bytes changed");
        var number = (RawJsonValue.NumberValue) document.root().member("number").orElseThrow();
        var text = (RawJsonValue.StringValue) document.root().member("text").orElseThrow();
        require(number.lexeme().equals("1.00e+2") && text.value().equals("a"), "Reader semantics changed");
        document.bytes()[0] = 0;
        require(Arrays.equals(document.bytes(), original), "Original bytes are mutable");
        rejected("{\"x\":1,\"x\":2}".getBytes(StandardCharsets.UTF_8), 64,
                WireDecodeException.Reason.INVALID_JSON);
        rejected(new byte[] {'{', '"', (byte) 0xff, '"', ':', '0', '}'}, 64,
                WireDecodeException.Reason.INVALID_UTF8);
        rejected(input, input.length - 1, WireDecodeException.Reason.BYTE_LIMIT);
        System.out.println("PROTOCOL_BOM_CONSUMER_OK");
    }

    private static void rejected(byte[] input, int limit, WireDecodeException.Reason reason) {
        try {
            StrictJsonReader.read(input, limit);
            throw new AssertionError("Invalid transport accepted: " + reason);
        } catch (WireDecodeException failure) {
            require(failure.reason() == reason, "Wrong rejection: " + failure.reason());
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
