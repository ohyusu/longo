package io.github.ohyusu.longo.harness.step;

/**
 * Whether one typed contribution failure rejects the entire step snapshot.
 */
public enum ContributionRequirement {
    /**
     * No model request may be sent without this contribution.
     */
    REQUIRED,
    /**
     * Omit the contribution atomically and retain a bounded diagnostic.
     */
    OPTIONAL
}
