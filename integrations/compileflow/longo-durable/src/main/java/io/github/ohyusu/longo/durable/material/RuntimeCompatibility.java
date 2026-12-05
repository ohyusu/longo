package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RuntimeCompatibility(String releaseRef, String runtimeDescriptorRef, ActorRef qualificationAuthority,
        String approvalRecordId, Instant verifiedAt, List<Blob> evidence) implements Material {
    public static final String SCHEMA = "compileflow-agent.runtime-compatibility/v1";

    public String schema() {
        return SCHEMA;
    }

    public String decision() {
        return "ALLOWED";
    }

    /**
     * Retains an allowed qualification decision for an exact Release and runtime pair.
     * Construction does not authenticate the qualification actor or validate external evidence.
     *
     * @param releaseRef digest of the exact Release being qualified
     * @param runtimeDescriptorRef digest of the exact runtime being qualified
     * @param qualificationAuthority actor recorded as making the qualification decision
     * @param approvalRecordId identity of the authority's original qualification record
     * @param verifiedAt original qualification time aligned to microseconds
     * @param evidence ordered supporting content references, from one through 64
     */
    public RuntimeCompatibility {
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        runtimeDescriptorRef = WireScalars.digest(runtimeDescriptorRef, "runtimeDescriptorRef");
        qualificationAuthority = Objects.requireNonNull(qualificationAuthority, "qualificationAuthority");
        approvalRecordId = WireScalars.opaqueRef(approvalRecordId, "approvalRecordId");
        verifiedAt = MaterialValues.instant(verifiedAt);
        evidence = MaterialValues.list(evidence, 1, 64, false, item -> Objects.requireNonNull(item, "item"));
    }

    /**
     * Reads canonical Release and runtime qualification decision bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release and runtime qualification decision
     * @return the immutable Release and runtime qualification decision after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RuntimeCompatibility read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RuntimeCompatibility::from);
    }

    /**
     * Reads and optionally checks the digest of canonical Release and runtime qualification decision bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release and runtime qualification decision
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable Release and runtime qualification decision after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RuntimeCompatibility read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RuntimeCompatibility::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static RuntimeCompatibility from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "releaseRef", "runtimeDescriptorRef", "qualificationAuthority", "approvalRecordId",
                        "verifiedAt", "evidence", "decision"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")),
                "schema");
        MaterialValues.same("ALLOWED", MaterialValues.string(f.get("decision")), "decision");
        return new RuntimeCompatibility(MaterialValues.string(f.get("releaseRef")),
                MaterialValues.string(f.get("runtimeDescriptorRef")), ActorRef.from(f.get("qualificationAuthority")),
                MaterialValues.string(f.get("approvalRecordId")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("verifiedAt"))),
                MaterialValues.array(f.get("evidence"), false, item -> Blob.from(item)));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "releaseRef", releaseRef,
                "runtimeDescriptorRef", runtimeDescriptorRef, "qualificationAuthority", qualificationAuthority,
                "approvalRecordId", approvalRecordId, "verifiedAt", verifiedAt, "evidence", evidence, "decision",
                "ALLOWED");
    }

    @Override
    public String toString() {
        return "RuntimeCompatibility[redacted]";
    }
}
