package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.List;

/**
 * Desired new-Session policy. Domain and stable actor come from trusted authentication.
 *
 * @param expectedRevision original compare-and-set revision, part of the command intent
 * @param defaultReleaseRef exact desired default
 * @param admittedReleaseRefs exact desired admitted set
 */
public record ReleaseAdmissionPolicyUpdate(long expectedRevision, String defaultReleaseRef,
        List<String> admittedReleaseRefs) {
    /**
     * Validates the compare-and-set revision and snapshots the desired admitted Release set.
     *
     * @param expectedRevision original policy revision required by the command
     * @param defaultReleaseRef exact desired default Release
     * @param admittedReleaseRefs exact desired admitted Release set
     */
    public ReleaseAdmissionPolicyUpdate {
        WireScalars.positiveCount(expectedRevision, "expectedRevision");
        defaultReleaseRef = WireScalars.digest(defaultReleaseRef, "defaultReleaseRef");
        admittedReleaseRefs = ManagementValues.releases(admittedReleaseRefs, defaultReleaseRef);
    }

    @Override
    public String toString() {
        return "ReleaseAdmissionPolicyUpdate[redacted]";
    }
}
