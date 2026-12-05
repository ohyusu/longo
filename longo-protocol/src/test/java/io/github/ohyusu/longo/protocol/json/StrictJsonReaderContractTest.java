package io.github.ohyusu.longo.protocol.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Fixed input bytes and explicit depth/length recipes, independent of the implementation.
 */
class StrictJsonReaderContractTest {
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedBytes")
    void fixedInvalidInputsAreRejectedWithoutLeakingSource(String id, String reason, byte[] input) {
        WireDecodeException failure =
                assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(input, 65_536), id);
        if (!reason.equals("REJECT")) {
            assertEquals(WireDecodeException.Reason.valueOf(reason), failure.reason(), id);
        }
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("canary_"));
        assertFalse(failure.toString().contains("tools.jackson"));
    }

    static Stream<Arguments> rejectedBytes() throws Exception {
        Properties vectors = new Properties();
        try (InputStream input =
                StrictJsonReaderContractTest.class.getResourceAsStream("/strict-json/rejections.properties")) {
            if (input == null) {
                throw new AssertionError("Missing independent raw-byte vectors");
            }
            vectors.load(input);
        }
        return Arrays
            .stream(vectors.getProperty("ids").split(","))
            .map(id -> Arguments.of(id, vectors.getProperty(id + ".reason"),
                    Base64.getDecoder().decode(vectors.getProperty(id + ".base64"))));
    }

    @Test
    void escapedNulSurrogatePairAndInternalBomHaveExactDecodedValues() {
        String slash = Character.toString(92);
        String escaped = "{" + quote("nul") + ":" + quote(slash + "u0000") + "," + quote("pair") + ":"
                + quote(slash + "uD83D" + slash + "uDE00") + "," + quote("bom") + ":"
                + quote(Character.toString(0xFEFF)) + "}";
        byte[] raw = utf8(escaped);
        RawJsonDocument document = StrictJsonReader.read(raw, raw.length);
        assertEquals(Character.toString(0), string(document, "nul"));
        assertEquals(new String(Character.toChars(0x1F600)), string(document, "pair"));
        assertEquals(Character.toString(0xFEFF), string(document, "bom"));
        assertArrayEquals(raw, document.bytes());
    }

    @Test
    void everyJsonControlEscapeAndAllUtf8WidthsDecodeWithoutNormalization() {
        String slash = Character.toString(92);
        String controls = slash + "b" + slash + "f" + slash + "n" + slash + "r" + slash + "t" + slash
                + Character.toString(34) + slash + slash + slash + "/";
        String expectedControls = new String(new char[] {8, 12, 10, 13, 9, 34, 92, 47});
        String literal = "a" + Character.toString(0x00E9) + Character.toString(0x4E2D)
                + new String(Character.toChars(0x1F600)) + Character.toString(0x10FFFF);
        String input =
                "{" + quote("controls") + ":" + quote(controls) + "," + quote("literal") + ":" + quote(literal) + "}";
        RawJsonDocument parsed = StrictJsonReader.read(utf8(input), 1024);
        assertEquals(expectedControls, string(parsed, "controls"));
        assertEquals(literal, string(parsed, "literal"));
    }

    @Test
    void supplementaryPropertyNamesAndCanonicalEquivalentsStayDistinct() {
        String supplementary = new String(Character.toChars(0x1F600));
        String nfc = Character.toString(0x00E9);
        String nfd = "e" + Character.toString(0x0301);
        String raw = "{" + quote(supplementary) + ":0," + quote(nfc) + ":1," + quote(nfd) + ":2," + quote("nested")
                + ":{" + quote(supplementary) + ":3}}";
        RawJsonValue.ObjectValue root = StrictJsonReader.read(utf8(raw), 1024).root();
        assertEquals(List.of(supplementary, nfc, nfd, "nested"), List.copyOf(root.members().keySet()));
        assertEquals("1", assertInstanceOf(RawJsonValue.NumberValue.class, root.member(nfc).orElseThrow()).lexeme());
        assertEquals("2", assertInstanceOf(RawJsonValue.NumberValue.class, root.member(nfd).orElseThrow()).lexeme());
    }

    @ParameterizedTest
    @ValueSource(strings = {"-0", "0", "1.0", "1e400", "1E+400", "1e-400", "9223372036854775808",
            "1e10000000000", "1234567890123456789012345678901234567890"})
    void jsonNumberLexemesAreNeverConvertedToNumericValues(String lexeme) {
        byte[] raw = utf8("{" + quote("n") + ":" + lexeme + "}");
        RawJsonDocument parsed = StrictJsonReader.read(raw, raw.length);
        assertEquals(lexeme,
                assertInstanceOf(RawJsonValue.NumberValue.class, parsed.root().member("n").orElseThrow()).lexeme());
        assertArrayEquals(raw, parsed.bytes());
    }

    @Test
    void genericSyntaxDoesNotImposeCurrentFieldOrDefaultLibraryNameAndNumberLimits() {
        String unknownName = "future".repeat(10_000);
        String longNumber = "9".repeat(8192);
        String raw = "{" + quote(unknownName) + ":" + longNumber + "}";
        RawJsonValue.ObjectValue root = StrictJsonReader.read(utf8(raw), 100_000).root();
        assertEquals(longNumber,
                assertInstanceOf(RawJsonValue.NumberValue.class, root.member(unknownName).orElseThrow()).lexeme());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 63, 64})
    void rootCountsAsOneContainerDepth(int depth) {
        byte[] raw = nestedArrays(depth);
        assertArrayEquals(raw, StrictJsonReader.read(raw, raw.length).bytes());
    }

    @Test
    void sixtyFifthContainerIsAPreciseDepthFailure() {
        byte[] raw = nestedArrays(65);
        assertReason(raw, raw.length, WireDecodeException.Reason.DEPTH_LIMIT);
    }

    @ParameterizedTest
    @ValueSource(ints = {64, 65})
    void mixedArrayAndObjectContainersShareTheDepthBudget(int depth) {
        String nested = "0";
        for (int level = depth; level > 1; level--) {
            nested = level % 2 == 0 ? "[" + nested + "]" : "{" + quote("x") + ":" + nested + "}";
        }
        byte[] raw = utf8("{" + quote("x") + ":" + nested + "}");
        if (depth == 64) {
            assertArrayEquals(raw, StrictJsonReader.read(raw, raw.length).bytes());
        } else {
            assertReason(raw, raw.length, WireDecodeException.Reason.DEPTH_LIMIT);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {32, 1_048_576, 16_777_216})
    void exactRawByteCapIsInclusiveAndTheNextByteIsRejected(int cap) {
        byte[] exact = asciiObject(cap);
        assertEquals(cap, exact.length);
        RawJsonDocument parsed = StrictJsonReader.read(exact, cap);
        assertEquals(cap, parsed.byteLength());
        assertEquals(cap - 8, string(parsed, "x").length());
        assertArrayEquals(exact, parsed.bytes());
        assertReason(asciiObject(cap + 1), cap, WireDecodeException.Reason.BYTE_LIMIT);
    }

    @Test
    void multibyteTextUsesTransportBytesRatherThanUtf16Length() {
        String emoji = new String(Character.toChars(0x1F600));
        String content = emoji.repeat(1024);
        byte[] raw = utf8("{" + quote("x") + ":" + quote(content) + "}");
        assertEquals(4104, raw.length);
        assertEquals(content, string(StrictJsonReader.read(raw, 4104), "x"));
        assertReason(raw, 4103, WireDecodeException.Reason.BYTE_LIMIT);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 16_777_217, Integer.MAX_VALUE})
    void invalidLimitsAreCallerErrors(int cap) {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> StrictJsonReader.read(utf8("{}"), cap));
        assertFalse(failure instanceof WireDecodeException);
    }

    @Test
    void nullInputIsNotAProtocolRejectionAndConstantsMatchTheContract() {
        assertThrows(NullPointerException.class, () -> StrictJsonReader.read((byte[]) null, 2));
        assertEquals(MAX_BYTES, StrictJsonReader.MAX_SUPPORTED_BYTES);
        assertEquals(64, StrictJsonReader.MAX_DEPTH);
    }

    @ParameterizedTest
    @MethodSource("jsonWhitespace")
    void allFourJsonWhitespaceCharactersAreAllowedAroundTheRoot(int codePoint) {
        String whitespace = Character.toString(codePoint);
        byte[] raw = utf8(whitespace + "{}" + whitespace);
        assertArrayEquals(raw, StrictJsonReader.read(raw, raw.length).bytes());
    }

    static IntStream jsonWhitespace() {
        return IntStream.of(0x20, 0x09, 0x0A, 0x0D);
    }

    private static byte[] nestedArrays(int depth) {
        return utf8("{" + quote("a") + ":" + "[".repeat(depth - 1) + "0" + "]".repeat(depth - 1) + "}");
    }

    private static byte[] asciiObject(int bytes) {
        return utf8("{" + quote("x") + ":" + quote("a".repeat(bytes - 8)) + "}");
    }

    private static String string(RawJsonDocument document, String member) {
        return assertInstanceOf(RawJsonValue.StringValue.class, document.root().member(member).orElseThrow()).value();
    }

    private static void assertReason(byte[] raw, int cap, WireDecodeException.Reason expected) {
        WireDecodeException failure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(raw, cap));
        assertEquals(expected, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static String quote(String value) {
        return Character.toString(34) + value + Character.toString(34);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
