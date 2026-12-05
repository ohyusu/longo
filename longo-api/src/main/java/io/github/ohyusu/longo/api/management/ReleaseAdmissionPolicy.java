package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One immutable policy fact for new Session admission in an exact execution domain.
 * It does not change existing Sessions, grant execution authority, or permit retirement.
 *
 * @param domainRef original trusted execution-domain identity
 * @param revision original monotonically assigned policy revision
 * @param defaultReleaseRef exact default for a new CREATE without an explicit Release
 * @param admittedReleaseRefs bounded unique set allowed for new CREATE, stored in sorted order
 * @param recordedAt original database observation time, not a claimed commit instant
 * @param origin bootstrap or an accepted management command
 * @param actor original command actor, absent only for bootstrap
 */
public record ReleaseAdmissionPolicy(String domainRef, long revision, String defaultReleaseRef,
        List<String> admittedReleaseRefs, Instant recordedAt, Origin origin, Optional<IntentActor> actor) {
    /**
     * Wire schema identifier for an immutable release-admission policy fact.
     */
    public static final String SCHEMA = "compileflow-agent.release-admission-policy/v1";

    /**
     * Origin of the recorded policy fact.
     */
    public enum Origin {
        /**
         * Initial revision created without a management command actor.
         */
        BOOTSTRAP,
        /**
         * Later revision produced by an accepted management command.
         */
        COMMAND
    }

    /**
     * Validates and snapshots the exact admitted Release set and policy provenance.
     *
     * @param domainRef trusted execution-domain identity
     * @param revision monotonically assigned policy revision
     * @param defaultReleaseRef default Release for a new CREATE without an explicit Release
     * @param admittedReleaseRefs bounded unique admitted Release set, stored in sorted order
     * @param recordedAt database observation time, not a claimed commit instant
     * @param origin bootstrap or an accepted management command
     * @param actor command actor, absent only for bootstrap
     */
    public ReleaseAdmissionPolicy {
        domainRef = ManagementValues.domain(domainRef);
        WireScalars.positiveCount(revision, "revision");
        defaultReleaseRef = WireScalars.digest(defaultReleaseRef, "defaultReleaseRef");
        admittedReleaseRefs = ManagementValues.releases(admittedReleaseRefs, defaultReleaseRef);
        Objects.requireNonNull(recordedAt, "recordedAt");
        WireScalars.microInstant(recordedAt);
        Objects.requireNonNull(origin, "origin");
        actor = Objects.requireNonNull(actor, "actor");
        if (origin == Origin.BOOTSTRAP ? revision != 1 || actor.isPresent() : revision < 2 || actor.isEmpty()) {
            throw new IllegalArgumentException("Policy origin, revision and actor disagree");
        }
    }

    /**
     * Returns the wire schema for this policy fact.
     *
     * @return release-admission policy schema identifier
     */
    public String schema() {
        return SCHEMA;
    }

    @Override
    public String toString() {
        return "ReleaseAdmissionPolicy[redacted]";
    }
}
