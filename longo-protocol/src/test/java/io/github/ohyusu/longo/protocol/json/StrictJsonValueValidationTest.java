package io.github.ohyusu.longo.protocol.json;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class StrictJsonValueValidationTest {
    @Test
    void acceptsEveryRootAndPreservesNumericSyntaxWithoutConversion() {
        for (String value :
                new String[] {"null", "true", "false", "-0", "1e400", "1.0", "\"text\"", "[]", "{}",
                " \t\r\n[null,true,{\"n\":1e400}]\n",
                "1".repeat(17000), "{\"" + "n".repeat(9000) + "\":null}"}) {
            assertDoesNotThrow(() -> StrictJsonReader.validateValue(value, 100000));
        }
    }

    @Test
    void validatesLazyDecodedStringsAndDecodedDuplicateNames() {
        String slash = Character.toString(92);
        rejected("\"" + slash + "uD800\"", WireDecodeException.Reason.INVALID_JSON);
        rejected("{\"x\":[{\"y\":\"" + slash + "uDC00\"}]}", WireDecodeException.Reason.INVALID_JSON);
        rejected("{\"a\":1,\"" + slash + "u0061\":2}", WireDecodeException.Reason.INVALID_JSON);
        rejected("{\"" + slash + "uD800\":0}", WireDecodeException.Reason.INVALID_JSON);
        assertDoesNotThrow(() -> StrictJsonReader.validateValue("\"" + slash + "uD83D" + slash + "uDE00\"", 100));
    }

    @Test
    void countsActualUtf8BytesWithoutReplacingRawSurrogates() {
        String json = "\"" + new String(Character.toChars(0x1f600)) + "\"";
        assertDoesNotThrow(() -> StrictJsonReader.validateValue(json, 6));
        assertEquals(WireDecodeException.Reason.BYTE_LIMIT,
                assertThrows(WireDecodeException.class, () -> StrictJsonReader.validateValue(json, 5)).reason());
        rejected("\"" + (char) 0xd800 + "\"", WireDecodeException.Reason.INVALID_JSON);
        rejected("\"" + (char) 0xdc00 + "\"", WireDecodeException.Reason.INVALID_JSON);
    }

    @Test
    void countsTheFirstContainerAsDepthOneAndRejectsExtensions() {
        assertDoesNotThrow(() -> StrictJsonReader.validateValue("[".repeat(64) + "0" + "]".repeat(64), 1000));
        rejected("[".repeat(65) + "0" + "]".repeat(65), WireDecodeException.Reason.DEPTH_LIMIT);
        for (String value : new String[] {"", " \n", "{}[]", "1 2", "[1,]", "{a:1}", "NaN", "/*x*/0"}) {
            rejected(value, WireDecodeException.Reason.INVALID_JSON);
        }
        rejected(Character.toString(0xfeff) + "null", WireDecodeException.Reason.BOM);
    }

    @Test
    void doesNotRelaxTheExistingObjectReader() {
        assertDoesNotThrow(() -> StrictJsonReader.validateValue("[]", 2));
        WireDecodeException failure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.read("[]"
                    .getBytes(StandardCharsets.UTF_8), 2));
        assertEquals(WireDecodeException.Reason.ROOT_NOT_OBJECT, failure.reason());
        assertThrows(IllegalArgumentException.class, () -> StrictJsonReader.validateValue("0", 0));
        assertThrows(IllegalArgumentException.class, () -> StrictJsonReader.validateValue("0",
                StrictJsonReader.MAX_SUPPORTED_BYTES + 1));
    }

    private static void rejected(String value, WireDecodeException.Reason reason) {
        WireDecodeException failure =
                assertThrows(WireDecodeException.class, () -> StrictJsonReader.validateValue(value, 100000));
        assertEquals(reason, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }
}
