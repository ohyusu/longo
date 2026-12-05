package io.github.ohyusu.longo.protocol.json;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StrictJsonValueContractTest {
    private static final int CAP = 16 * 1024 * 1024;

    @Test
    void acceptsEverySingleRootAndPreservesUnboundedNumericLexemesWithoutConversion() {
        for (String value :
                List.of("null", "true", "false", "-0", "1e400", "-1E-999999", "9".repeat(4096),
                        "1." + "0".repeat(1024) + "1", "\"text\"", "[]", "{}", "[null,true,1e400]",
                        "{\"" + "k".repeat(70_000) + "\":1e400}")) {
            assertDoesNotThrow(() -> StrictJsonReader.validateValue(" \r\n\t" + value + " \r\n\t", CAP), value);
        }
    }

    @Test
    void rejectsDuplicatesAfterDecodingAndMalformedUnicodeInValuesAndNames() {
        String nestedDuplicate = "{\"x\":{\"a\":1,\"a\":2}}";
        String high = escaped("D800");
        String low = escaped("DC00");
        for (String value :
                List.of("{\"a\":1,\"a\":2}", "{\"a\":1,\"" + escaped("0061") + "\":2}", nestedDuplicate,
                        "\"" + high + "\"", "\"" + low + "\"", "\"" + low + high + "\"", "{\"" + high + "\":1}",
                        "\"" + (char) 0xD800 + "\"", "{\"" + (char) 0xDC00 + "\":1}")) {
            rejected(WireDecodeException.Reason.INVALID_JSON, value, CAP);
        }
        assertDoesNotThrow(() -> StrictJsonReader.validateValue("\"" + high + low + "\"", CAP));
    }

    @Test
    void acceptsExactly64ContainersAndRejects65WithoutNumericOrNameSideLimits() {
        for (String value : List.of("[".repeat(64) + "1e400" + "]".repeat(64),
                "{\"x\":".repeat(64) + "0" + "}".repeat(64))) {
            assertDoesNotThrow(() -> StrictJsonReader.validateValue(value, CAP));
        }
        rejected(WireDecodeException.Reason.DEPTH_LIMIT, "[".repeat(65) + "0" + "]".repeat(65), CAP);
        rejected(WireDecodeException.Reason.DEPTH_LIMIT, "{\"x\":".repeat(65) + "0" + "}".repeat(65), CAP);
    }

    @Test
    void requiresOneStrictCompleteRootAndLeavesExistingObjectReadContractIntact() {
        String trailingComma = "{\"a\":1,}";
        for (String value :
                List.of("", " ", "null null", "{} []", "01", "+1", "NaN", "Infinity", "1.", "1e", "[1,]", trailingComma,
                        "/*x*/null", "'x'", "{a:1}", "\"a\n\"")) {
            rejected(WireDecodeException.Reason.INVALID_JSON, value, CAP);
        }
        rejected(WireDecodeException.Reason.BOM, Character.toString(0xFEFF) + "null", CAP);
        for (String value : List.of("null", "1e400", "[]", "true", "\"x\"")) {
            var failure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(value.getBytes(
                            StandardCharsets.UTF_8), CAP));
            assertEquals(WireDecodeException.Reason.ROOT_NOT_OBJECT, failure.reason());
        }
    }

    @Test
    void boundsActualUtf8BytesRatherThanCharsOrTokens() {
        String value = "\"" + Character.toString(0x1F600) + "\"";
        assertEquals(6, value.getBytes(StandardCharsets.UTF_8).length);
        assertDoesNotThrow(() -> StrictJsonReader.validateValue(value, 6));
        rejected(WireDecodeException.Reason.BYTE_LIMIT, value, 5);
        assertDoesNotThrow(() -> StrictJsonReader.validateValue("0" + " ".repeat(CAP - 1), CAP));
        rejected(WireDecodeException.Reason.BYTE_LIMIT, "0" + " ".repeat(CAP), CAP);
        assertThrows(IllegalArgumentException.class, () -> StrictJsonReader.validateValue("0", 0));
        assertThrows(IllegalArgumentException.class, () -> StrictJsonReader.validateValue("0", CAP + 1));
        assertThrows(NullPointerException.class, () -> StrictJsonReader.validateValue(null, CAP));
    }

    private static void rejected(WireDecodeException.Reason reason, String value, int cap) {
        var failure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.validateValue(value, cap));
        assertEquals(reason, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static String escaped(String digits) {
        return Character.toString(92) + "u" + digits;
    }
}
