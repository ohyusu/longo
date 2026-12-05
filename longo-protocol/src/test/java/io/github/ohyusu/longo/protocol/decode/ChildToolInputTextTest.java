package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChildToolInputTextTest {
    @Test
    void rejectsUnpairedSurrogatesBeforeUtf8CanReplaceThem() {
        for (char unit : new char[] {0xD800, 0xDC00}) {
            String input = "before" + unit + "after";
            WireDecodeException failure = assertThrows(WireDecodeException.class,
                    () -> ChildWorkReader.toolSubmit(submission(input)));
            assertEquals(WireDecodeException.Reason.INVALID_JSON, failure.reason());
        }
    }

    @Test
    void preservesSupplementaryCharactersInValidToolInput() {
        String input = "hello " + new String(Character.toChars(0x1F680));
        var request = ChildWorkReader.toolSubmit(submission(input));
        assertEquals(input, ((MessageContent.Text) request.submission().content().get(0)).value());
    }

    @Test
    void retainsTheOriginalUtf8ByteLimit() {
        String input = "x".repeat(CommandIntentCodec.MAX_INTENT_BYTES);
        WireDecodeException failure = assertThrows(WireDecodeException.class,
                () -> ChildWorkReader.toolSubmit(submission(input)));
        assertEquals(WireDecodeException.Reason.BYTE_LIMIT, failure.reason());
    }

    private static String submission(String input) {
        return "{\"destination\":{\"kind\":\"NEW_SESSION\",\"target\":{\"targetId\":\"child\","
                + "\"bindingRef\":\"sha256:" + "a".repeat(64) + "\"}},\"input\":\"" + input + "\"}";
    }
}
