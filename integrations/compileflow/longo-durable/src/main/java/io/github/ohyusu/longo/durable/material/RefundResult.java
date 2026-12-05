package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RefundResult(BusinessOperationIdentity operation, TargetResource resource, String refundId, long amountMinor,
        long orderVersionAfter) implements Material {
    public static final String SCHEMA = "compileflow-agent.refund-result/v1";

    public String schema() {
        return SCHEMA;
    }

    public String currency() {
        return "CNY";
    }

    /**
     * Validates a reported refund result and its target-domain association; construction does not prove commit.
     *
     * @param operation original business identity and intent reference
     * @param resource order resource in the operation's target domain
     * @param refundId target-assigned refund identity
     * @param amountMinor positive refunded amount in CNY minor units
     * @param orderVersionAfter positive order version reported after the refund
     */
    public RefundResult {
        operation = Objects.requireNonNull(operation, "operation");
        resource = Objects.requireNonNull(resource, "resource");
        refundId = WireScalars.opaqueRef(refundId, "refundId");
        amountMinor = WireScalars.positiveCount(amountMinor, "amountMinor");
        orderVersionAfter = WireScalars.positiveCount(orderVersionAfter, "orderVersionAfter");
        MaterialValues.sameDomain(operation.identity(), resource);
    }

    /**
     * Reads canonical refund result bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the refund result
     * @return the immutable refund result after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RefundResult read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RefundResult::from);
    }

    /**
     * Reads and optionally checks the digest of canonical refund result bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the refund result
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable refund result after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RefundResult read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RefundResult::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static RefundResult from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "operation", "resource", "refundId", "amountMinor", "currency", "orderVersionAfter"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        MaterialValues.same("CNY", MaterialValues.string(f.get("currency")), "currency");
        return new RefundResult(BusinessOperationIdentity.from(f.get("operation")), TargetResource.from(f.get("resource")),
                MaterialValues.string(f.get("refundId")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("amountMinor")), "amountMinor"),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("orderVersionAfter")), "orderVersionAfter"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "operation", operation, "resource",
                resource, "refundId", refundId, "amountMinor", amountMinor, "currency", "CNY", "orderVersionAfter",
                orderVersionAfter);
    }

    @Override
    public String toString() {
        return "RefundResult[redacted]";
    }
}
