package io.github.ohyusu.longo.api.wire;

import org.assertj.core.api.Assertions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class CommandIntentScalarsContractTest {
    @ParameterizedTest
    @ValueSource(longs = {0, 1, 9_007_199_254_740_993L, Long.MAX_VALUE})
    void wideCountsKeepTheExactSignedLongNonnegativeDomain(long value) {
        assertThat(WireScalars.wideUInt(value, "revision")).isEqualTo(value);
        assertThat(WireScalars.parseWideUInt(Long.toString(value), "revision")).isEqualTo(value);
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 9_007_199_254_740_993L, Long.MAX_VALUE})
    void positiveCountsPreserveValuesBeyondDoublePrecision(long value) {
        assertThat(WireScalars.positiveCount(value, "count")).isEqualTo(value);
        assertThat(WireScalars.parsePositiveCount(Long.toString(value), "count")).isEqualTo(value);
    }

    @ParameterizedTest
    @MethodSource("invalidDecimals")
    void rawScalarHelpersRejectAlternateOrOutOfRangeSpellingsBeforeConversion(String value) {
        assertThatThrownBy(() -> WireScalars.parseWideUInt(value, "revision")).isInstanceOf(
                IllegalArgumentException.class);
        assertThatThrownBy(() -> WireScalars.parsePositiveCount(value, "count")).isInstanceOf(
                IllegalArgumentException.class);
    }

    static Stream<String> invalidDecimals() {
        return Stream.of("", "01", "+1", "-0", "-1", "1e0", "1.0", " 1", "1 ", "1\n", "١", "１", "9223372036854775808",
                "9".repeat(100), String.valueOf((char) 0) + "1", "0x1");
    }

    @Test
    void typedInvalidCountsAndPositiveZeroAreRejected() {
        for (long value : new long[] {-1, Long.MIN_VALUE}) {
            assertThatThrownBy(() -> WireScalars.wideUInt(value, "revision")).isInstanceOf(
                    IllegalArgumentException.class);
            assertThatThrownBy(() -> WireScalars.positiveCount(value, "count")).isInstanceOf(
                    IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> WireScalars.positiveCount(0, "count")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WireScalars.parsePositiveCount("0", "count")).isInstanceOf(
                IllegalArgumentException.class);
    }

    @ParameterizedTest
    @MethodSource("validOpaque")
    void opaqueSyntaxRetainsExactAsciiIdentity(String value) {
        assertThat(WireScalars.opaqueRef(value, "identity")).isEqualTo(value);
    }

    static Stream<String> validOpaque() {
        return Stream.of("a", "A", "0", "._~-", "Ab_9.-~", "x".repeat(256));
    }

    @ParameterizedTest
    @MethodSource("invalidOpaque")
    void opaqueSyntaxDoesNotTrimDecodeOrAcceptUnicode(String value) {
        assertThatThrownBy(() -> WireScalars.opaqueRef(value, "identity")).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<String> invalidOpaque() {
        return Stream.of("", "a b", "a/b", "é", " x", "x ", "x\n", "%41", "a+b", "x".repeat(257));
    }

    @Test
    void digestIsAnExactAlgorithmAndLowercaseHexScalar() {
        String lower = "sha256:" + "0123456789abcdef".repeat(4);
        assertThat(WireScalars.digest(lower, "materialRef")).isEqualTo(lower);
        assertThat(WireScalars.digest("sha256:" + "0".repeat(64), "materialRef")).isEqualTo("sha256:" + "0".repeat(64));
    }

    @ParameterizedTest
    @MethodSource("invalidDigest")
    void digestRejectsWrongDomainLengthCaseAndSuffix(String value) {
        assertThatThrownBy(() -> WireScalars.digest(value, "materialRef")).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<String> invalidDigest() {
        return Stream.of("", "0".repeat(64), "sha256:" + "A".repeat(64), "SHA256:" + "0".repeat(64),
                "sha256:" + "0".repeat(63), "sha256:" + "0".repeat(65), "sha256:" + "0".repeat(64) + "\n",
                "sha256:" + "g".repeat(64));
    }

    @ParameterizedTest
    @MethodSource("validGuaranteeIds")
    void guaranteeIdIsSyntaxNotACurrentCapabilityAllowlist(String value) {
        assertThat(WireScalars.guaranteeId(value)).isEqualTo(value);
    }

    static Stream<String> validGuaranteeIds() {
        return Stream.of("a", "future.unsupported-capability", "a0.-", "a".repeat(160));
    }

    @ParameterizedTest
    @MethodSource("invalidGuaranteeIds")
    void guaranteeIdRejectsNoncanonicalOrOversizeNames(String value) {
        assertThatThrownBy(() -> WireScalars.guaranteeId(value)).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<String> invalidGuaranteeIds() {
        return Stream.of("", "A", ".a", "a_b", "a\n", " a", "a ", "a".repeat(161), "é");
    }

    @Test
    void nullScalarInputsUseTheDeclaredNullBoundary() {
        assertThatThrownBy(() -> WireScalars.opaqueRef(null, "identity")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> WireScalars.digest(null, "materialRef")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> WireScalars.guaranteeId(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> WireScalars.parseWideUInt(null, "revision")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> WireScalars.parsePositiveCount(null, "count")).isInstanceOf(NullPointerException.class);
    }

    @Test
    void controlledErrorsDoNotExposeInputInMessagesOrCauses() {
        String decimalSecret = "987654321012345678909876543210";
        String identitySecret = "SECRET_IDENTITY/invalid";
        assertRedactedFailure(() -> WireScalars.parseWideUInt(decimalSecret, "revision"), decimalSecret);
        assertRedactedFailure(() -> WireScalars.parsePositiveCount(decimalSecret, "count"), decimalSecret);
        assertRedactedFailure(() -> WireScalars.opaqueRef(identitySecret, "identity"), identitySecret);
        assertRedactedFailure(() -> WireScalars.digest(identitySecret, "materialRef"), identitySecret);
        assertRedactedFailure(() -> WireScalars.guaranteeId(identitySecret), identitySecret);
    }

    private static void assertRedactedFailure(Runnable action, String secret) {
        Throwable failure = Assertions.catchThrowable(action::run);
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        for (Throwable current = failure; current != null; current = current.getCause()) {
            assertThat(String.valueOf(current.getMessage())).doesNotContain(secret);
        }
    }
}
