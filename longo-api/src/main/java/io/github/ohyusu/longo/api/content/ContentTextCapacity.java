package io.github.ohyusu.longo.api.content;

import java.util.Objects;

/**
 * Counts bounded text capacity for specified first-party content fields.
 *
 * <p>A paired surrogate consumes one unit; every other UTF-16 code unit consumes
 * one unit. This count is a Unicode scalar count only for well-formed text.
 * It does not change wire validation, retained byte limits or runtime quotas.</p>
 *
 * @hidden
 */
public final class ContentTextCapacity {
    private ContentTextCapacity() {
    }

    /**
     * Checks content capacity while preserving the original string.
     *
     * <p>No trimming, normalization or Unicode validity check is performed.
     * Empty text is permitted, including when the capacity is zero.</p>
     *
     * @param value exact content text
     * @param maxCapacity nonnegative maximum paired-or-single-unit count
     * @return the original string
     * @throws NullPointerException if value is null
     * @throws IllegalArgumentException if the bound is negative or capacity is exceeded
     */
    public static String require(String value, int maxCapacity) {
        if (maxCapacity < 0) {
            throw new IllegalArgumentException("Text bound must not be negative");
        }
        Objects.requireNonNull(value, "value");
        int units = value.length();
        if (units > 2L * maxCapacity) {
            throw new IllegalArgumentException("Content text exceeds its capacity");
        }
        if (units <= maxCapacity) {
            return value;
        }
        int capacity = 0;
        for (int index = 0; index < units; index++) {
            if (Character.isHighSurrogate(value.charAt(index)) && index + 1 < units
                    && Character.isLowSurrogate(value.charAt(index + 1))) {
                index++;
            }
            if (++capacity > maxCapacity) {
                throw new IllegalArgumentException("Content text exceeds its capacity");
            }
        }
        return value;
    }
}
