package io.github.ohyusu.longo.harness.step;

import java.util.Objects;

/**
 * Frozen Host registration facts for one borrowed typed contribution.
 *
 * @param <T> borrowed typed contribution contract
 * @param contribution borrowed contribution instance
 * @param identity stable provider identity and revision
 * @param requirement whether failure may omit the contribution
 */
public record ContributionRegistration<T>(T contribution, ContributionIdentity identity,
        ContributionRequirement requirement) {
    /**
     * Retains the non-null borrowed contribution, frozen identity and requirement.
     *
     * @param contribution borrowed contribution instance
     * @param identity stable provider identity and revision
     * @param requirement whether failure may omit the contribution
     */
    public ContributionRegistration {
        contribution = Objects.requireNonNull(contribution, "contribution");
        identity = Objects.requireNonNull(identity, "identity");
        requirement = Objects.requireNonNull(requirement, "requirement");
    }
}
