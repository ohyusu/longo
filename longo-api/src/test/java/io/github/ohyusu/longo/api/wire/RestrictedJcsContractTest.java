package io.github.ohyusu.longo.api.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Literal RFC-derived bytes for the package-private, no-number writer.
 */
class RestrictedJcsContractTest {
    @Test
    void objectKeysUseUtf16OrderRatherThanUnicodeCodePointOrder() {
        Map<String, RestrictedJcs.Value> values = new LinkedHashMap<>();
        values.put("\ue000", RestrictedJcs.string("private"));
        values.put("😀", RestrictedJcs.string("emoji"));
        assertThat(RestrictedJcs.encode(RestrictedJcs.object(values), 1024))
            .isEqualTo("{\"😀\":\"emoji\",\"\ue000\":\"private\"}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void stringEscapingUsesTheExactRestrictedJcsRules() {
        String raw = String.valueOf((char) 0) + "\b\t\n\f\r" + (char) 31 + "\"\\/\u2028\u2029";
        byte[] expected = "\"\\u0000\\b\\t\\n\\f\\r\\u001f\\\"\\\\/\u2028\u2029\"".getBytes(StandardCharsets.UTF_8);
        assertThat(RestrictedJcs.encode(RestrictedJcs.string(raw), 1024)).isEqualTo(expected);
    }

    @Test
    void nestedObjectSortingNeverReordersArrayElements() {
        RestrictedJcs.Value value = RestrictedJcs.object(Map.of("z",
                RestrictedJcs.array(List.of(RestrictedJcs.object(Map.of("b", RestrictedJcs.string("2"), "a",
                        RestrictedJcs.string("1"))))), "a",
                RestrictedJcs.array(List.of(RestrictedJcs.string("z"), RestrictedJcs.string("a")))));
        assertThat(RestrictedJcs.encode(value, 1024))
            .isEqualTo("{\"a\":[\"z\",\"a\"],\"z\":[{\"a\":\"1\",\"b\":\"2\"}]}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void typedValuesUseCanonicalLiteralsAndBase64WithoutBeanBinding() {
        RestrictedJcs.Value value = RestrictedJcs.object(Map.of("a", RestrictedJcs.bool(true), "b",
                RestrictedJcs.bool(false), "c", RestrictedJcs.base64(1, () -> new byte[] {'a'})));
        assertThat(RestrictedJcs.encode(value, 1024))
            .isEqualTo("{\"a\":true,\"b\":false,\"c\":\"YQ==\"}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void factoriesFreezeCallerOwnedContainers() {
        List<RestrictedJcs.Value> list = new ArrayList<>(List.of(RestrictedJcs.string("before")));
        Map<String, RestrictedJcs.Value> map = new HashMap<>();
        map.put("a", RestrictedJcs.array(list));
        map.put("b", RestrictedJcs.string("two"));
        RestrictedJcs.Value frozen = RestrictedJcs.object(map);
        list.clear();
        map.clear();
        assertThat(RestrictedJcs.encode(frozen, 1024))
            .isEqualTo("{\"a\":[\"before\"],\"b\":\"two\"}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void nullValuesAndMalformedKeysCannotEnterCanonicalOutput() {
        assertThatThrownBy(() -> RestrictedJcs.string(null))
            .isInstanceOfAny(IllegalArgumentException.class, NullPointerException.class);
        List<RestrictedJcs.Value> nullable = new ArrayList<>();
        nullable.add(null);
        assertThatThrownBy(() -> RestrictedJcs.array(nullable))
            .isInstanceOfAny(IllegalArgumentException.class, NullPointerException.class);
        Map<String, RestrictedJcs.Value> nullKey = new HashMap<>();
        nullKey.put(null, RestrictedJcs.string("x"));
        assertThatThrownBy(() -> RestrictedJcs.object(nullKey))
            .isInstanceOfAny(IllegalArgumentException.class, NullPointerException.class);
        assertThatThrownBy(() -> RestrictedJcs.encode(RestrictedJcs.object(Map.of(String.valueOf((char) 0xD800),
                        RestrictedJcs.string("x"))), 1024))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rootContainerDepthOneMakesSixtyFourLegalAndSixtyFiveIllegal() {
        RestrictedJcs.Value sixtyFour = nestedArrays(64);
        assertThat(RestrictedJcs.encode(sixtyFour, 1024)).hasSize(64 * 2 + 3);
        RestrictedJcs.Value sixtyFive = nestedArrays(65);
        assertThatThrownBy(() -> RestrictedJcs.encode(sixtyFive, 1024)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void byteBudgetIncludesUtf8AndEscapingAndReturnsNoPartialBytes() {
        RestrictedJcs.Value value = RestrictedJcs.string("😀" + (char) 0);
        byte[] expected = "\"😀\\u0000\"".getBytes(StandardCharsets.UTF_8);
        assertThat(expected).hasSize(12);
        assertThat(RestrictedJcs.encode(value, 12)).isEqualTo(expected);
        assertThatThrownBy(() -> RestrictedJcs.encode(value, 11)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void base64RequestsBytesOnlyWhenItsQuotedValueFitsTheRemainingBudget() {
        var reads = new AtomicInteger();
        var value = RestrictedJcs.base64(2, () -> {
            reads.incrementAndGet();
            return new byte[] {1, 2};
        });
        var array = RestrictedJcs.array(List.of(RestrictedJcs.string("x"), value));
        assertThatThrownBy(() -> RestrictedJcs.encode(array, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThat(reads).hasValue(0);
        assertThat(RestrictedJcs.encode(array, 12)).isEqualTo("[\"x\",\"AQI=\"]".getBytes(StandardCharsets.US_ASCII));
        assertThat(reads).hasValue(1);
    }

    @Test
    void base64RejectsBytesThatDoNotMatchTheirDeclaredLength() {
        var value = RestrictedJcs.base64(3, () -> new byte[] {1, 2});
        assertThatThrownBy(() -> RestrictedJcs.encode(value, 6)).isInstanceOf(IllegalArgumentException.class);
    }

    private static RestrictedJcs.Value nestedArrays(int containers) {
        RestrictedJcs.Value value = RestrictedJcs.string("x");
        for (int index = 0; index < containers; index++) {
            value = RestrictedJcs.array(List.of(value));
        }
        return value;
    }
}
