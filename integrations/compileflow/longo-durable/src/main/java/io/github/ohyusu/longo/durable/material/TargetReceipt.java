package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record TargetReceipt(BusinessOperationIdentity operation, TargetResource resource, String preparedCallRef, String approvalFactRef,
        String dispatchEvidenceRef, String resultRef, Instant recordedAt) implements Material {
    public static final String SCHEMA = "compileflow-agent.target-receipt/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Retains original target receipt references and checks their target-domain association.
     * Constructing or decoding the value does not establish that a transaction committed.
     *
     * @param operation original business identity joined to its exact intent
     * @param resource target order in the same authority, tenant and application
     * @param preparedCallRef digest of the original prepared call
     * @param approvalFactRef digest of the original adopted approval
     * @param dispatchEvidenceRef digest of dispatch evidence retained by the target transaction
     * @param resultRef digest of the original refund result
     * @param recordedAt original target receipt time aligned to microseconds
     */
    public TargetReceipt {
        operation = Objects.requireNonNull(operation, "operation");
        resource = Objects.requireNonNull(resource, "resource");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        approvalFactRef = WireScalars.digest(approvalFactRef, "approvalFactRef");
        dispatchEvidenceRef = WireScalars.digest(dispatchEvidenceRef, "dispatchEvidenceRef");
        resultRef = WireScalars.digest(resultRef, "resultRef");
        recordedAt = MaterialValues.instant(recordedAt);
        MaterialValues.sameDomain(operation.identity(), resource);
    }

    /**
     * Reads canonical original target receipt bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the original target receipt
     * @return the immutable original target receipt after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static TargetReceipt read(byte[] bytes) {
        return MaterialValues.read(bytes, null, TargetReceipt::from);
    }

    /**
     * Reads and optionally checks the digest of canonical original target receipt bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the original target receipt
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable original target receipt after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static TargetReceipt read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, TargetReceipt::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static TargetReceipt from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "operation", "resource", "preparedCallRef", "approvalFactRef", "dispatchEvidenceRef",
                        "resultRef", "recordedAt"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new TargetReceipt(BusinessOperationIdentity.from(f.get("operation")), TargetResource.from(f.get("resource")),
                MaterialValues.string(f.get("preparedCallRef")), MaterialValues.string(f.get("approvalFactRef")),
                MaterialValues.string(f.get("dispatchEvidenceRef")), MaterialValues.string(f.get("resultRef")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("recordedAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "operation", operation, "resource",
                resource, "preparedCallRef", preparedCallRef, "approvalFactRef", approvalFactRef, "dispatchEvidenceRef",
                dispatchEvidenceRef, "resultRef", resultRef, "recordedAt", recordedAt);
    }

    @Override
    public String toString() {
        return "TargetReceipt[redacted]";
    }
}
