package io.github.ohyusu.longo.api.content;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * Tests the declared pair grammar, without computing expected capacity from production code.
 */
class ContentTextCapacityContractTest {
    private static final String CAPACITY = "Content text exceeds its capacity";
    private static final String NEGATIVE = "Text bound must not be negative";

    @Test
    void returnsOriginalValuesForDeclaredCapacityGrammar() throws IOException {
        InputStream source = ContentTextCapacityContractTest.class.getResourceAsStream("/exact-text-helper/golden.tsv");
        if (source == null) {
            throw new IOException("Missing independent capacity fixture");
        }
        int rows = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.US_ASCII))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#") || line.isEmpty()) {
                    continue;
                }
                String[] columns = line.split("\\|", -1);
                assertEquals(6, columns.length);
                String[] numbers = columns[1].isEmpty() ? new String[0] : columns[1].split(",");
                char[] units = new char[numbers.length];
                for (int index = 0; index < numbers.length; index++) {
                    units[index] = (char) Integer.parseInt(numbers[index], 16);
                }
                String value = new String(units);
                int capacity = Integer.parseInt(columns[2]);
                assertSame(value, ContentTextCapacity.require(value, capacity), columns[0]);
                assertSame(value, ContentTextCapacity.require(value, capacity + 1), columns[0]);
                if (capacity > 0) {
                    invalid(() -> ContentTextCapacity.require(value, capacity - 1), CAPACITY);
                }
                rows++;
            }
        }
        assertEquals(25, rows);
    }

    @Test
    void distinguishesCapacityFromUtf16LengthAtTheBoundary() {
        String pair = chars(0xd800, 0xdc00);
        String lone = chars(0xd800);
        for (int capacity : new int[] {0, 1, 2, 256, 1_024}) {
            String pairs = pair.repeat(capacity);
            String lones = lone.repeat(capacity);
            String basic = "A".repeat(capacity);
            assertSame(pairs, ContentTextCapacity.require(pairs, capacity));
            assertSame(lones, ContentTextCapacity.require(lones, capacity));
            assertSame(basic, ContentTextCapacity.require(basic, capacity));
            invalid(() -> ContentTextCapacity.require(pairs + pair, capacity), CAPACITY);
            invalid(() -> ContentTextCapacity.require(lones + lone, capacity), CAPACITY);
            invalid(() -> ContentTextCapacity.require(basic + "A", capacity), CAPACITY);
            if (capacity > 0) {
                String sameUnitsButNoPairs = "A".repeat(2 * capacity);
                assertEquals(pairs.length(), sameUnitsButNoPairs.length());
                invalid(() -> ContentTextCapacity.require(sameUnitsButNoPairs, capacity), CAPACITY);
            }
        }
        String highHighLow = chars(0xd800, 0xd800, 0xdc00);
        String highLowLow = chars(0xd800, 0xdc00, 0xdc00);
        String lowHigh = chars(0xdc00, 0xd800);
        for (String value : new String[] {highHighLow, highLowLow, lowHigh}) {
            assertSame(value, ContentTextCapacity.require(value, 2));
            invalid(() -> ContentTextCapacity.require(value, 1), CAPACITY);
        }
    }

    @Test
    void handlesLargeAndIntegerMaximumCapsWithoutChangingUnits() {
        int capacity = 4_194_304;
        String pairs = chars(0xd83d, 0xde00).repeat(capacity);
        assertEquals(8_388_608, pairs.length());
        assertSame(pairs, ContentTextCapacity.require(pairs, capacity));
        invalid(() -> ContentTextCapacity.require(pairs, capacity - 1), CAPACITY);
        invalid(() -> ContentTextCapacity.require(pairs + "A", capacity), CAPACITY);
        String exact = chars(0xd800, 0, 0xdc00, 0x20, 0xfeff);
        assertSame(exact, ContentTextCapacity.require(exact, Integer.MAX_VALUE));
        String pair = chars(0xd800, 0xdc00);
        assertSame(pair, ContentTextCapacity.require(pair, Integer.MAX_VALUE));
        assertSame("", ContentTextCapacity.require("", 0));
    }

    @Test
    void rejectsInvalidConfigurationWithFixedFailures() {
        NullPointerException failure =
                assertThrows(NullPointerException.class, () -> ContentTextCapacity.require(null, 1));
        assertEquals("value", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        invalid(() -> ContentTextCapacity.require("", -1), NEGATIVE);
        invalid(() -> ContentTextCapacity.require("SECRET_CAPACITY_42", -1), NEGATIVE);
        invalid(() -> ContentTextCapacity.require("SECRET_CAPACITY_42", 0), CAPACITY);
        invalid(() -> ContentTextCapacity.require(chars(0xd800), 0), CAPACITY);
    }

    private static void invalid(Executable operation, String message) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, operation);
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static String chars(int... values) {
        char[] units = new char[values.length];
        for (int index = 0; index < values.length; index++) {
            units[index] = (char) values[index];
        }
        return new String(units);
    }
}
