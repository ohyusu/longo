package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import io.github.ohyusu.longo.durable.material.SessionBinding;
import io.github.ohyusu.longo.durable.material.ExecutionRegistration;

/**
 * Verified original input supplied by the first-party observation adopter, not an execution capability.
 * @hidden
 */
public record ReadDisclosureSource(TurnRef turnRef, CommandRef submitCommandRef, String runId, String deploymentDigest,
        String releaseRef, EffectiveProfile profile, Instant sessionCreatedAt, Instant acceptedAt, Instant boundAt,
        long sourceVisibilityRevision, long committedHistoryHead, String originalFrameRef,
        String materializationEffectId, String materializationObservationRef, DurableStepEvidence fullStep,
        DurableToolBinding actualBinding, ToolCall sourceCall, Optional<SessionBinding> sessionBinding,
        Optional<ExecutionRegistration> executionRegistration) {
    /**
     * Preview source without a target Session binding. Strong sources use the explicit original value.
     *
     * @param turnRef exact Turn that produced the original read
     * @param submitCommandRef original accepted SUBMIT command for that Turn
     * @param runId native Run bound to that Turn
     * @param deploymentDigest exact runtime deployment digest
     * @param releaseRef content identity of the original publication
     * @param profile effective profile retained at acceptance
     * @param sessionCreatedAt original Session creation instant
     * @param acceptedAt original command acceptance instant
     * @param boundAt instant the Turn was bound to execution
     * @param sourceVisibilityRevision visibility revision retained with the accepted source
     * @param committedHistoryHead original committed history horizon
     * @param originalFrameRef exact input frame reference for the original invocation
     * @param materializationEffectId identity of the original materialization effect
     * @param materializationObservationRef exact retained materialization observation
     * @param fullStep complete materialized step containing the original visible Tool
     * @param actualBinding actual runtime Tool binding verified against that step
     * @param sourceCall exact original read Tool call
     */
    public ReadDisclosureSource(TurnRef turnRef, CommandRef submitCommandRef, String runId, String deploymentDigest,
            String releaseRef, EffectiveProfile profile, Instant sessionCreatedAt, Instant acceptedAt, Instant boundAt,
            long sourceVisibilityRevision, long committedHistoryHead, String originalFrameRef,
            String materializationEffectId, String materializationObservationRef, DurableStepEvidence fullStep,
            DurableToolBinding actualBinding, ToolCall sourceCall) {
        this(turnRef, submitCommandRef, runId, deploymentDigest, releaseRef, profile, sessionCreatedAt, acceptedAt,
                boundAt, sourceVisibilityRevision, committedHistoryHead, originalFrameRef, materializationEffectId,
                materializationObservationRef, fullStep, actualBinding, sourceCall, Optional.empty(), Optional.empty());
    }

    /**
     * Validates the original read association, its chronology and any retained CREATE binding.
     * These facts identify the source; they do not authorize execution or current disclosure.
     *
     * @param turnRef exact Turn that produced the original read
     * @param submitCommandRef original accepted SUBMIT command for that Turn
     * @param runId native Run bound to that Turn
     * @param deploymentDigest exact runtime deployment digest
     * @param releaseRef content identity of the original publication
     * @param profile effective profile retained at acceptance
     * @param sessionCreatedAt original Session creation instant
     * @param acceptedAt original command acceptance instant
     * @param boundAt instant the Turn was bound to execution
     * @param sourceVisibilityRevision visibility revision retained with the accepted source
     * @param committedHistoryHead original committed history horizon
     * @param originalFrameRef exact input frame reference for the original invocation
     * @param materializationEffectId identity of the original materialization effect
     * @param materializationObservationRef exact retained materialization observation
     * @param fullStep complete materialized step containing the original visible Tool
     * @param actualBinding actual runtime Tool binding verified against that step
     * @param sourceCall exact original read Tool call
     * @param sessionBinding original CREATE binding, or empty for an unbound preview source
     * @param executionRegistration registration retained with that binding; present exactly when the binding is present
     * @throws IllegalArgumentException if source identities, chronology, Tool contracts or registration joins differ
     */
    public ReadDisclosureSource {
        Objects.requireNonNull(turnRef);
        Objects.requireNonNull(submitCommandRef);
        Objects.requireNonNull(profile);
        runId = WireScalars.opaqueRef(runId, "runId");
        deploymentDigest = DurableBindingIdentities.requireDigest(deploymentDigest, "deploymentDigest");
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        WireScalars.microInstant(sessionCreatedAt);
        WireScalars.microInstant(acceptedAt);
        WireScalars.microInstant(boundAt);
        WireScalars.wideUInt(sourceVisibilityRevision, "sourceVisibilityRevision");
        WireScalars.wideUInt(committedHistoryHead, "committedHistoryHead");
        originalFrameRef = WireScalars.digest(originalFrameRef, "originalFrameRef");
        materializationEffectId = WireScalars.opaqueRef(materializationEffectId, "materializationEffectId");
        materializationObservationRef = WireScalars.digest(materializationObservationRef,
                "materializationObservationRef");
        Objects.requireNonNull(fullStep);
        Objects.requireNonNull(actualBinding);
        Objects.requireNonNull(sourceCall);
        Objects.requireNonNull(sessionBinding);
        Objects.requireNonNull(executionRegistration);
        if (sessionBinding.isPresent() != executionRegistration.isPresent()) {
            throw new IllegalArgumentException("Original binding and execution registration must be retained together");
        }
        if (sessionBinding.isPresent()) {
            SessionBinding original = sessionBinding.orElseThrow();
            executionRegistration.orElseThrow().validateSessionBinding(original);
            if (!original.sessionRef().equals(turnRef.sessionRef()) || !original.releaseRef().equals(releaseRef)
                    || !original.effectiveProfileDigest().equals(profile.digest())
                    || !original.boundAt().equals(sessionCreatedAt)) {
                throw new IllegalArgumentException("Original CREATE binding mismatch");
            }
        }
        var visible = fullStep
            .findTool(sourceCall.toolName())
            .orElseThrow(() -> new IllegalArgumentException("Original visible read Tool missing"));
        if (!turnRef.sessionRef().scope().equals(submitCommandRef.scope()) || sessionCreatedAt.isAfter(boundAt)
                || acceptedAt.isAfter(boundAt) || !sourceCall.toolName().equals(actualBinding.toolName())
                || actualBinding.tool().tool().effectKind() != EffectKind.READ_ONLY
                || !visible.provider().equals(actualBinding.tool().provider())
                || !visible.implementationDigest().equals(actualBinding.implementationDigest())
                || !visible
            .contractDigest()
            .equals(DurableBindingIdentities.toolContract(actualBinding.tool().tool()))
                || !visible
            .policyDigest()
            .equals(DurableBindingIdentities.recoveryContract(actualBinding.recoveryPlan()))) {
            throw new IllegalArgumentException("Original read association mismatch");
        }
    }

    @Override
    public String toString() {
        return "ReadDisclosureSource[redacted]";
    }
}
