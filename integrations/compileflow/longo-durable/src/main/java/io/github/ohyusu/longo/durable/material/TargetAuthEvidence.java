package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record TargetAuthEvidence(String targetAuthorityId, String tenantId, String applicationId, long securityRevision,
        Instant checkedAt, ActorRef initiator, ActorRef approver, ActorRef executor, String approvalFactRef) {
    public String kind() {
        return "TARGET_PG_GUARD";
    }

    public String ruleId() {
        return "PG_REFUND_EXACT_V1";
    }

    /**
     * Records a target security-guard observation for the exact actor set and adopted approval.
     *
     * @param targetAuthorityId target authority that performed the guarded checks
     * @param tenantId target tenant under that guard
     * @param applicationId target application under that guard
     * @param securityRevision nonnegative security revision observed while holding the guard
     * @param checkedAt original target check time aligned to microseconds
     * @param initiator original refund requester whose current grant was checked
     * @param approver actor whose adopted approval and current grant were checked
     * @param executor actual execution actor whose target permission was checked
     * @param approvalFactRef digest of the adopted approval used by those checks
     */
    public TargetAuthEvidence {
        targetAuthorityId = WireScalars.opaqueRef(targetAuthorityId, "targetAuthorityId");
        tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
        applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
        securityRevision = WireScalars.wideUInt(securityRevision, "securityRevision");
        checkedAt = MaterialValues.instant(checkedAt);
        initiator = Objects.requireNonNull(initiator, "initiator");
        approver = Objects.requireNonNull(approver, "approver");
        executor = Objects.requireNonNull(executor, "executor");
        approvalFactRef = WireScalars.digest(approvalFactRef, "approvalFactRef");
    }

    /**
     * Reads canonical target authorization observation bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the target authorization observation
     * @return the immutable target authorization observation after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static TargetAuthEvidence read(byte[] bytes) {
        return MaterialValues.read(bytes, null, TargetAuthEvidence::from);
    }

    /**
     * Reads and optionally checks the digest of canonical target authorization observation bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the target authorization observation
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable target authorization observation after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static TargetAuthEvidence read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, TargetAuthEvidence::from);
    }

    static TargetAuthEvidence from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("kind", "targetAuthorityId", "tenantId", "applicationId", "securityRevision", "checkedAt",
                        "initiator", "approver", "executor", "ruleId", "approvalFactRef"));
        MaterialValues.same("TARGET_PG_GUARD", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("PG_REFUND_EXACT_V1", MaterialValues.string(f.get("ruleId")), "ruleId");
        return new TargetAuthEvidence(MaterialValues.string(f.get("targetAuthorityId")),
                MaterialValues.string(f.get("tenantId")), MaterialValues.string(f.get("applicationId")),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("securityRevision")), "securityRevision"),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("checkedAt"))),
                ActorRef.from(f.get("initiator")), ActorRef.from(f.get("approver")), ActorRef.from(f.get("executor")),
                MaterialValues.string(f.get("approvalFactRef")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "TARGET_PG_GUARD", "targetAuthorityId", targetAuthorityId, "tenantId",
                tenantId, "applicationId", applicationId, "securityRevision", securityRevision, "checkedAt", checkedAt,
                "initiator", initiator, "approver", approver, "executor", executor, "ruleId", "PG_REFUND_EXACT_V1",
                "approvalFactRef", approvalFactRef);
    }

    @Override
    public String toString() {
        return "TargetAuthEvidence[redacted]";
    }
}
