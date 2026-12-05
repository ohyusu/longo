package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ApprovalFact(InteractionRef interactionRef, long interactionRevision, String preparedCallRef,
        CommandRef responseCommandRef, String responseCommandMaterialRef, String approverTrustRef,
        ApprovalDecision decision, String approvalPolicyRef, String adoptionEvidenceRef, long adoptedSessionRevision,
        Instant waitObservedAt, Instant projectedAt, Instant expiresAt, long sourceVisibilityRevision)
        implements Material {
    public static final String SCHEMA = "compileflow-agent.approval-fact/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Validates retained approval associations without authenticating the approver or granting execution.
     *
     * @param interactionRef exact approval Interaction
     * @param interactionRevision positive revision of that Interaction
     * @param preparedCallRef digest of the prepared business call
     * @param responseCommandRef command that supplied the decision
     * @param responseCommandMaterialRef digest of the retained response command material
     * @param approverTrustRef digest of the approver's retained trust evidence
     * @param decision closed approve or reject decision
     * @param approvalPolicyRef digest of the exact approval policy
     * @param adoptionEvidenceRef digest of original native adoption evidence
     * @param adoptedSessionRevision positive Session revision at adoption
     * @param waitObservedAt first retained application Wait observation time at microsecond precision
     * @param projectedAt retained Session projection time at microsecond precision
     * @param expiresAt retained approval expiry time at microsecond precision
     * @param sourceVisibilityRevision nonnegative visibility revision of the original source
     */
    public ApprovalFact {
        interactionRef = Objects.requireNonNull(interactionRef, "interactionRef");
        interactionRevision = WireScalars.positiveCount(interactionRevision, "interactionRevision");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        responseCommandRef = Objects.requireNonNull(responseCommandRef, "responseCommandRef");
        responseCommandMaterialRef = WireScalars.digest(responseCommandMaterialRef, "responseCommandMaterialRef");
        approverTrustRef = WireScalars.digest(approverTrustRef, "approverTrustRef");
        decision = Objects.requireNonNull(decision, "decision");
        approvalPolicyRef = WireScalars.digest(approvalPolicyRef, "approvalPolicyRef");
        adoptionEvidenceRef = WireScalars.digest(adoptionEvidenceRef, "adoptionEvidenceRef");
        adoptedSessionRevision = WireScalars.positiveCount(adoptedSessionRevision, "adoptedSessionRevision");
        waitObservedAt = MaterialValues.instant(waitObservedAt);
        projectedAt = MaterialValues.instant(projectedAt);
        expiresAt = MaterialValues.instant(expiresAt);
        sourceVisibilityRevision = WireScalars.wideUInt(sourceVisibilityRevision, "sourceVisibilityRevision");
        MaterialValues.same(interactionRef.turnRef().sessionRef().scope(), responseCommandRef.scope(), "response scope");
        if (decision instanceof ApprovalDecision.Approve a) {
            MaterialValues.same(preparedCallRef, a.preparedCallRef(), "approved PreparedCall");
        }
    }

    /**
     * Decodes canonical approval fact fields and validates their local invariants.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated approval fact fields, without establishing current authority
     */
    public static ApprovalFact read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ApprovalFact::from);
    }

    /**
     * Decodes canonical approval fact fields and optionally verifies the retained digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit digest comparison
     * @return validated approval fact fields matching the supplied digest when present
     */
    public static ApprovalFact read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ApprovalFact::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static ApprovalFact from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "interactionRef", "interactionRevision", "preparedCallRef", "responseCommandRef",
                        "responseCommandMaterialRef", "approverTrustRef", "decision", "approvalPolicyRef",
                        "adoptionEvidenceRef", "adoptedSessionRevision", "waitObservedAt", "projectedAt",
                        "expiresAt", "sourceVisibilityRevision"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new ApprovalFact(MaterialValues.interactionRef(f.get("interactionRef")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("interactionRevision")),
                        "interactionRevision"), MaterialValues.string(f.get("preparedCallRef")),
                MaterialValues.commandRef(f.get("responseCommandRef")),
                MaterialValues.string(f.get("responseCommandMaterialRef")),
                MaterialValues.string(f.get("approverTrustRef")), MaterialValues.approvalDecision(f.get("decision")),
                MaterialValues.string(f.get("approvalPolicyRef")), MaterialValues.string(f.get("adoptionEvidenceRef")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("adoptedSessionRevision")),
                        "adoptedSessionRevision"),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("waitObservedAt"))),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("projectedAt"))),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("expiresAt"))),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("sourceVisibilityRevision")),
                        "sourceVisibilityRevision"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "interactionRef", interactionRef,
                "interactionRevision", interactionRevision, "preparedCallRef", preparedCallRef, "responseCommandRef",
                responseCommandRef, "responseCommandMaterialRef", responseCommandMaterialRef, "approverTrustRef",
                approverTrustRef, "decision", decision, "approvalPolicyRef", approvalPolicyRef, "adoptionEvidenceRef",
                adoptionEvidenceRef, "adoptedSessionRevision", adoptedSessionRevision, "waitObservedAt",
                waitObservedAt, "projectedAt", projectedAt, "expiresAt", expiresAt, "sourceVisibilityRevision",
                sourceVisibilityRevision);
    }

    @Override
    public String toString() {
        return "ApprovalFact[redacted]";
    }
}
