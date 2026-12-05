package io.github.ohyusu.longo.harness;

/**
 * Immutable structural limits for one Harness composition and step snapshot.
 *
 * @param maxContextContributors maximum Context contributors/projectors
 * @param maxToolProviders maximum Tool providers or exposure policies per role
 * @param maxContextItems maximum materialized Context items
 * @param maxContextCharacters maximum materialized Context text size in UTF-16 code units
 * @param maxTools maximum materialized Tools
 * @param maxProblems maximum optional-provider diagnostics
 */
public record HarnessLimits(int maxContextContributors, int maxToolProviders, int maxContextItems,
        long maxContextCharacters, int maxTools, int maxProblems) {
    /**
     * Validates hard, implementation-independent composition bounds.
     *
     * @param maxContextContributors maximum Context contributors/projectors
     * @param maxToolProviders maximum Tool providers or exposure policies per role
     * @param maxContextItems maximum materialized Context items
     * @param maxContextCharacters maximum materialized Context characters
     * @param maxTools maximum materialized Tools
     * @param maxProblems maximum optional-provider diagnostics
     */
    public HarnessLimits {
        positive(maxContextContributors, 256, "maxContextContributors");
        positive(maxToolProviders, 256, "maxToolProviders");
        positive(maxContextItems, 4_096, "maxContextItems");
        if (maxContextCharacters < 1 || maxContextCharacters > 16_777_216L) {
            throw new IllegalArgumentException("maxContextCharacters must be in [1, 16777216]");
        }
        positive(maxTools, 4_096, "maxTools");
        positive(maxProblems, 1_024, "maxProblems");
    }

    /**
     * {@return conservative default limits}
     */
    public static HarnessLimits defaults() {
        return new HarnessLimits(64, 64, 1_024, 4_194_304L, 1_024, 128);
    }

    private static void positive(int value, int maximum, String name) {
        if (value < 1 || value > maximum) {
            throw new IllegalArgumentException(name + " must be in [1, " + maximum + "]");
        }
    }
}
