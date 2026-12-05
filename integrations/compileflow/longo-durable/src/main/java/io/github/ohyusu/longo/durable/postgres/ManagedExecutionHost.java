package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.durable.runtime.ReleaseExecutionSubject;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;

/**
 * Trusted exact execution registration, independent of business write authority. Not a public extension SPI.
 * @hidden
 */
public interface ManagedExecutionHost {
    /**
     * Lists release identities registered by this trusted host.
     * @return the release digests available for exact publication lookup
     */
    Set<String> releaseRefs();

    /** Whether this Host is qualified to enforce the current execution eligibility contract.
     * Unqualified deployments must return false; this is trusted deployment input. */
    default boolean supportsExecutionEligibility() { return false; }

    /** Confirms qualification for the exact execution domain, distinct from the Session command scope. */
    default void requireExecutionEligibilityDomain(String domainRef, ScopeContext actualScope, String qualificationRef) {
        throw new UnsupportedOperationException("Execution eligibility domain is not qualified");
    }

    /** Resolves the retained original reviewed subject without requiring it to remain time-valid.
     * Current qualification and permissions are checked separately at new admission. */
    default ReleaseExecutionSubject executionSubject(String releaseRef) {
        throw new UnsupportedOperationException("Execution eligibility subject is not qualified");
    }


    /**
     * Resolves the exact retained publication identified by a release digest.
     * @param releaseRef digest of the original release manifest
     * @return the matching immutable publication
     */
    ReleaseManifest publication(String releaseRef);

    /**
     * Current trusted publication availability; does not itself claim runtime qualification.
     *
     * @param releaseRef exact publication whose current availability must be established
     */
    void requireCurrentPublication(String releaseRef);

    /**
     * Resolves a frozen Session binding from the host's trusted execution registration.
     * @param owner trusted Session owner for whom the binding is prepared
     * @param release exact publication selected for the new Session
     * @param definitionDigest digest of the agent definition bound by that publication
     * @param profile effective Session profile selected for admission
     * @return the prepared binding and its retained original material
     */
    SessionBindingResolver.Prepared prepareSession(TrustedOwner owner, ReleaseManifest release, String definitionDigest,
            EffectiveProfile profile);

    /**
     * Checks that a frozen Session binding joins its original execution registration.
     * @param frozen binding retained when the Session was created
     * @param originalRegistration exact registration selected for that original binding
     */
    void verifySessionBinding(SessionBinding frozen, ExecutionRegistration originalRegistration);

    /** Exact schema requiring online resource revalidation; the marker is not an access grant. */
    String ONLINE_READ_RESOURCE_SCHEMA = "cfa.managed-online-read-resource/v1";

    /** A declared online resource always requires its original current-access adapter. */
    default boolean requiresOnlineReadAccess(String releaseRef) {
        return publication(releaseRef).resourceContracts().values().stream()
                .anyMatch(value -> value instanceof ReadResourceContract read
                        && ONLINE_READ_RESOURCE_SCHEMA.equals(read.contract().schemaId()));
    }

    /** Borrowed resource authority/adapter; absent integration never grants online access. */
    default Optional<ReadAccess> readAccess() { return Optional.empty(); }

    /**
     * Verified original owner/source identity, not a reusable authorization capability.
     * The source runtime constructs it after validating original command, receipt and binding joins.
     */
    record ReadInvocation(OriginalInvocation original, IntentActor actor, String ownerBindingRef,
            SessionBinding binding) {
        public ReadInvocation {
            Objects.requireNonNull(original); Objects.requireNonNull(actor); Objects.requireNonNull(binding);
            ownerBindingRef = WireScalars.digest(ownerBindingRef, "ownerBindingRef");
            if (!binding.sessionRef().equals(original.sessionRef()) || !binding.releaseRef().equals(original.releaseRef())
                    || !binding.effectiveProfileDigest().equals(original.profile().digest()))
                throw new IllegalArgumentException("Online READ source binding mismatch");
        }
        @Override public String toString() { return "ReadInvocation[redacted]"; }
    }

    /**
     * Thin Host integration of declared online READs. Current checks must be bounded/nonblocking:
     * result selection calls them inside the original source transaction. It creates no ledger.
     */
    interface ReadAccess {
        /** Checks all declared resource scopes required by this exact original application. */
        void requireCurrent(ReadInvocation source);
        /** Invokes only the exact registered READ adapter after a fresh current access check. */
        ToolResult dispatch(ReadInvocation source, DurableToolBinding binding,
                ToolInvocation invocation, DurableEffectContext attempt);
    }

    /**
     * Immutable identity and observation cut of an already admitted invocation.
     * @param turnRef original admitted Turn
     * @param submitCommandRef command that admitted that Turn
     * @param runId native Run bound to the original Turn
     * @param deploymentDigest agent binding identity retained at admission
     * @param releaseRef original publication digest
     * @param profile effective profile retained for the Session
     * @param sessionCreatedAt original Session creation time
     * @param acceptedAt original Turn acceptance time
     * @param boundAt time the Turn was bound to its native Run
     * @param committedHistoryHead history head adopted at binding
     * @param sourceVisibilityRevision disclosure revision of the observed source
     */
    record OriginalInvocation(TurnRef turnRef, CommandRef submitCommandRef, String runId, String deploymentDigest,
            String releaseRef, EffectiveProfile profile, Instant sessionCreatedAt, Instant acceptedAt, Instant boundAt,
            long committedHistoryHead, long sourceVisibilityRevision) {
        /**
         * Validates the original identity fields and bounded observation values.
         * @param turnRef original admitted Turn
         * @param submitCommandRef command that admitted that Turn
         * @param runId native Run bound to the original Turn
         * @param deploymentDigest agent binding identity retained at admission
         * @param releaseRef original publication digest
         * @param profile effective profile retained for the Session
         * @param sessionCreatedAt original Session creation time
         * @param acceptedAt original Turn acceptance time
         * @param boundAt time the Turn was bound to its native Run
         * @param committedHistoryHead history head adopted at binding
         * @param sourceVisibilityRevision disclosure revision of the observed source
         */
        public OriginalInvocation {
            Objects.requireNonNull(turnRef);
            Objects.requireNonNull(submitCommandRef);
            Objects.requireNonNull(profile);
            runId = WireScalars.opaqueRef(runId, "runId");
            deploymentDigest = DurableBindingIdentities.requireDigest(deploymentDigest, "deploymentDigest");
            releaseRef = WireScalars.digest(releaseRef, "releaseRef");
            WireScalars.microInstant(sessionCreatedAt);
            WireScalars.microInstant(acceptedAt);
            WireScalars.microInstant(boundAt);
            WireScalars.wideUInt(committedHistoryHead, "committedHistoryHead");
            WireScalars.wideUInt(sourceVisibilityRevision, "sourceVisibilityRevision");
        }

        /**
         * Returns the Session that owns the original Turn.
         * @return the Session reference embedded in {@code turnRef}
         */
        public SessionRef sessionRef() {
            return turnRef.sessionRef();
        }
    }
}
