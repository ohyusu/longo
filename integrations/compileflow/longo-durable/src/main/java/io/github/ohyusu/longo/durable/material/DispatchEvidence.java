package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record DispatchEvidence(OccurrenceRef occurrenceRef, String dispatchAttemptId, String preparedCallRef,
        String approvalFactRef, String commandTrustRef, String sessionBindingRef, String releaseRef, BusinessOperationIdentity operation,
        TargetAuthEvidence authorization, CredentialResolutionEvidence credentialResolution, BudgetEvidence budget,
        ExecutionAuthorityEvidence executionAuthority, String runtimeAttestationRef, long sourceVisibilityRevision)
        implements Material {
    public static final String SCHEMA = "compileflow-agent.dispatch-evidence/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Validates dispatch metadata and requires its Run, Effect, approval and target identities to agree.
     *
     * @param occurrenceRef exact Run and Effect occurrence
     * @param dispatchAttemptId identity of this dispatch attempt
     * @param preparedCallRef digest of the exact prepared business call
     * @param approvalFactRef digest of the retained approval fact
     * @param commandTrustRef digest of the initiating command's trust evidence
     * @param sessionBindingRef digest of the Session execution binding
     * @param releaseRef digest of the retained release manifest
     * @param operation target operation identity and intent digest
     * @param authorization retained target authorization evidence for the same approval and target
     * @param credentialResolution retained credential resolution metadata
     * @param budget retained tool-call reservation evidence
     * @param executionAuthority retained authority evidence for the same Run and Effect
     * @param runtimeAttestationRef digest of the runtime attestation
     * @param sourceVisibilityRevision nonnegative visibility revision of the original source
     */
    public DispatchEvidence {
        occurrenceRef = Objects.requireNonNull(occurrenceRef, "occurrenceRef");
        dispatchAttemptId = WireScalars.opaqueRef(dispatchAttemptId, "dispatchAttemptId");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        approvalFactRef = WireScalars.digest(approvalFactRef, "approvalFactRef");
        commandTrustRef = WireScalars.digest(commandTrustRef, "commandTrustRef");
        sessionBindingRef = WireScalars.digest(sessionBindingRef, "sessionBindingRef");
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        operation = Objects.requireNonNull(operation, "operation");
        authorization = Objects.requireNonNull(authorization, "authorization");
        credentialResolution = Objects.requireNonNull(credentialResolution, "credentialResolution");
        budget = Objects.requireNonNull(budget, "budget");
        executionAuthority = Objects.requireNonNull(executionAuthority, "executionAuthority");
        runtimeAttestationRef = WireScalars.digest(runtimeAttestationRef, "runtimeAttestationRef");
        sourceVisibilityRevision = WireScalars.wideUInt(sourceVisibilityRevision, "sourceVisibilityRevision");
        MaterialValues.same(occurrenceRef.runRef(), executionAuthority.runRef(), "dispatch Run");
        MaterialValues.same(occurrenceRef.effectId(), executionAuthority.effectId(), "dispatch Effect");
        MaterialValues.same(approvalFactRef, authorization.approvalFactRef(), "authorization approval");
        MaterialValues.same(operation.identity().targetAuthorityId(), authorization.targetAuthorityId(),
                "target authority");
        MaterialValues.same(operation.identity().tenantId(), authorization.tenantId(), "target tenant");
        MaterialValues.same(operation.identity().applicationId(), authorization.applicationId(), "target application");
    }

    /**
     * Decodes retained dispatch evidence and checks its local Run, Effect and target joins.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated dispatch associations; current dispatch authority must still be established
     */
    public static DispatchEvidence read(byte[] bytes) {
        return MaterialValues.read(bytes, null, DispatchEvidence::from);
    }

    /**
     * Decodes retained dispatch evidence and checks its local Run, Effect and target joins and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated dispatch associations; current dispatch authority must still be established
     */
    public static DispatchEvidence read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, DispatchEvidence::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static DispatchEvidence from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "occurrenceRef", "dispatchAttemptId", "preparedCallRef", "approvalFactRef",
                        "commandTrustRef", "sessionBindingRef", "releaseRef", "operation", "authorization",
                        "credentialResolution", "budget", "executionAuthority", "runtimeAttestationRef",
                        "sourceVisibilityRevision"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new DispatchEvidence(OccurrenceRef.from(f.get("occurrenceRef")),
                MaterialValues.string(f.get("dispatchAttemptId")), MaterialValues.string(f.get("preparedCallRef")),
                MaterialValues.string(f.get("approvalFactRef")), MaterialValues.string(f.get("commandTrustRef")),
                MaterialValues.string(f.get("sessionBindingRef")), MaterialValues.string(f.get("releaseRef")),
                BusinessOperationIdentity.from(f.get("operation")), TargetAuthEvidence.from(f.get("authorization")),
                CredentialResolutionEvidence.from(f.get("credentialResolution")), BudgetEvidence.from(f.get("budget")),
                ExecutionAuthorityEvidence.from(f.get("executionAuthority")),
                MaterialValues.string(f.get("runtimeAttestationRef")),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("sourceVisibilityRevision")),
                        "sourceVisibilityRevision"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "occurrenceRef", occurrenceRef,
                "dispatchAttemptId", dispatchAttemptId, "preparedCallRef", preparedCallRef, "approvalFactRef",
                approvalFactRef, "commandTrustRef", commandTrustRef, "sessionBindingRef", sessionBindingRef,
                "releaseRef", releaseRef, "operation", operation, "authorization", authorization, "credentialResolution",
                credentialResolution, "budget", budget, "executionAuthority", executionAuthority,
                "runtimeAttestationRef", runtimeAttestationRef, "sourceVisibilityRevision", sourceVisibilityRevision);
    }

    @Override
    public String toString() {
        return "DispatchEvidence[redacted]";
    }
}
