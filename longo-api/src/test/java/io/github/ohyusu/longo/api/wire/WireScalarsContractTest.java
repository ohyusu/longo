package io.github.ohyusu.longo.api.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Project scalar policy is fixed explicitly; library regex/date defaults are not the oracle.
 */
class WireScalarsContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"0001-01-01T00:00:00.000000Z", "9999-12-31T23:59:59.999999Z",
            "2000-02-29T12:34:56.000001Z", "2026-10-23T01:02:03.123456Z"})
    void realUtcMicrosecondDatesKeepExactlySixDigits(String exact) {
        assertThat(WireScalars.parseMicroInstant(exact)).isEqualTo(Instant.parse(exact));
        assertThat(WireScalars.microInstant(Instant.parse(exact))).isEqualTo(exact);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0000-01-01T00:00:00.000000Z", "+10000-01-01T00:00:00.000000Z",
            "2025-02-29T00:00:00.000000Z", "2026-02-30T00:00:00.000000Z", "2026-13-01T00:00:00.000000Z",
            "2026-10-23T01:02:60.000000Z", "2026-10-23T24:00:00.000000Z", "2026-10-23T01:02:03Z",
            "2026-10-23T01:02:03.12345Z", "2026-10-23T01:02:03.1234560Z", "2026-10-23T01:02:03.123456001Z",
            "2026-10-23T01:02:03.123456+00:00", "2026-10-23T01:02:03.123456z",
            "2026-10-23T01:02:03.123456Z\n", " 2026-10-23T01:02:03.123456Z"})
    void microInstantRejectsOutOfDomainOrNoncanonicalText(String value) {
        assertThatThrownBy(() -> WireScalars.parseMicroInstant(value))
            .isInstanceOfAny(IllegalArgumentException.class, DateTimeException.class);
    }

    @Test
    void instantEntryDoesNotTruncateNanosecondsOrExpandTheYearDomain() {
        assertThat(WireScalars.microInstant(Instant.EPOCH)).isEqualTo("1970-01-01T00:00:00.000000Z");
        for (Instant value :
                new Instant[] {Instant.EPOCH.plusNanos(1), Instant.EPOCH.minusNanos(1),
                Instant.parse("0000-12-31T23:59:59.999999Z"), Instant.parse("+10000-01-01T00:00:00Z"),
                Instant.MIN, Instant.MAX}) {
            assertThatThrownBy(() -> WireScalars.microInstant(value))
                .isInstanceOfAny(IllegalArgumentException.class, DateTimeException.class);
        }
    }

    @ParameterizedTest
    @MethodSource("displayWhitespace")
    void displayNameRejectsEveryMemberOfTheFixedWhitespaceSet(int codePoint) {
        String blank = Character.toString(codePoint);
        assertThatThrownBy(() -> WireScalars.displayName(blank)).isInstanceOf(IllegalArgumentException.class);
        String wrapped = blank + "x" + blank;
        assertThat(WireScalars.displayName(wrapped)).isEqualTo(wrapped);
    }

    static IntStream displayWhitespace() {
        return IntStream.concat(IntStream.concat(IntStream.rangeClosed(0x0009, 0x000D),
                        IntStream.rangeClosed(0x2000, 0x200A)),
                IntStream.of(0x0020, 0x00A0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0085", "\u001c", " name ", "\u00a0x\ufeff"})
    void displayNameDoesNotInheritPythonOrJavaWhitespaceOrTrimmingDefaults(String value) {
        assertThat(WireScalars.displayName(value)).isEqualTo(value);
    }

    @Test
    void unicodeLimitsCountScalarsAndDoNotNormalizeThem() {
        String supplementary = "😀".repeat(1024);
        assertThat(WireScalars.displayName(supplementary)).isEqualTo(supplementary);
        assertThatThrownBy(() -> WireScalars.displayName(supplementary + "x")).isInstanceOf(
                IllegalArgumentException.class);
        assertThat(WireScalars.unicode("😀😀", "sample", 2)).isEqualTo("😀😀");
        assertThatThrownBy(() -> WireScalars.unicode("😀😀", "sample", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(WireScalars.unicode("e\u0301", "sample", 2)).isEqualTo("e\u0301");
        assertThat(WireScalars.unicode("\u00e9", "sample", 1)).isEqualTo("\u00e9");
        assertThat(WireScalars.unicode(Character.toString(0x10FFFF), "sample", 1)).isEqualTo(Character.toString(
                0x10FFFF));
    }

    @ParameterizedTest
    @MethodSource("malformedUnicode")
    void unicodeRejectsSurrogatesWithoutReplacement(String value) {
        assertThatThrownBy(() -> WireScalars.unicode(value, "sample", 10)).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<String> malformedUnicode() {
        return Stream.of(String.valueOf((char) 0xD800), String.valueOf((char) 0xDC00),
                new String(new char[] {(char) 0xD800, (char) 0xD800}),
                new String(new char[] {(char) 0xDC00, (char) 0xD800}), "😀" + (char) 0xD800);
    }

    @ParameterizedTest
    @MethodSource("validBase64")
    void canonicalBase64DecodesTheExactBytes(String encoded, byte[] expected) {
        assertThat(WireScalars.decodeBase64(encoded)).isEqualTo(expected);
    }

    static Stream<Arguments> validBase64() {
        return Stream.of(Arguments.of("", new byte[0]), Arguments.of("YQ==", new byte[] {'a'}),
                Arguments.of("YWI=", new byte[] {'a', 'b'}), Arguments.of("YWJj", new byte[] {'a', 'b', 'c'}),
                Arguments.of("AAEC/f7/", new byte[] {0, 1, 2, (byte) 253, (byte) 254, (byte) 255}));
    }

    @ParameterizedTest
    @ValueSource(strings = {"YR==", "YWJ=", "YQ", "YQ=", "YQ===", " YQ==", "YQ==\n", "AAEC_f7_", "a"})
    void base64DoesNotQuietlyRepairAnAlternateSpelling(String value) {
        assertThatThrownBy(() -> WireScalars.decodeBase64(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Text/Plain", " text/plain", "text/plain ", "text/plain;charset=utf-8", "text", ""})
    void wireMediaTypeRejectsInputThatTheHistoricalCarrierWouldNormalize(String value) {
        assertThatThrownBy(() -> WireScalars.mediaType(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void uriIsExactBoundedDataWithoutNormalization() {
        String raw = "https://EXAMPLE.test/a/../%7e?x=%2f";
        assertThat(WireScalars.uri(URI.create(raw))).isEqualTo(raw);
        assertThatThrownBy(() -> WireScalars.uri(URI.create("relative/path"))).isInstanceOf(
                IllegalArgumentException.class);
        String prefix = "https://example.test/";
        String exact = prefix + "a".repeat(8192 - prefix.length());
        assertThat(WireScalars.uri(URI.create(exact))).isEqualTo(exact);
        assertThatThrownBy(() -> WireScalars.uri(URI.create(exact + "x"))).isInstanceOf(IllegalArgumentException.class);
    }
}
