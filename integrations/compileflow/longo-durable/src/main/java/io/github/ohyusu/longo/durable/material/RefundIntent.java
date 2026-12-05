package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RefundIntent(BusinessKey operation, TargetResource resource, RefundParameters parameters,
        String businessSemanticsRef) implements Material {
    public static final String SCHEMA = "compileflow-agent.refund-intent/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Binds one original business request to exact CNY refund parameters and their target domain.
     *
     * @param operation original business request identity in the target authority
     * @param resource exact order resource in the same authority, tenant and application
     * @param parameters amount and expected order version for that same order
     * @param businessSemanticsRef digest identifying the exact refund semantics
     */
    public RefundIntent {
        operation = Objects.requireNonNull(operation, "operation");
        resource = Objects.requireNonNull(resource, "resource");
        parameters = Objects.requireNonNull(parameters, "parameters");
        businessSemanticsRef = WireScalars.digest(businessSemanticsRef, "businessSemanticsRef");
        MaterialValues.same(resource.resourceId(), parameters.orderId(), "refund resource");
        MaterialValues.sameDomain(operation, resource);
    }

    /**
     * Reads canonical refund intent bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the refund intent
     * @return the immutable refund intent after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RefundIntent read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RefundIntent::from);
    }

    /**
     * Reads and optionally checks the digest of canonical refund intent bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the refund intent
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable refund intent after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RefundIntent read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RefundIntent::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static RefundIntent from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "operation", "resource", "parameters", "businessSemanticsRef"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new RefundIntent(BusinessKey.from(f.get("operation")), TargetResource.from(f.get("resource")),
                RefundParameters.from(f.get("parameters")), MaterialValues.string(f.get("businessSemanticsRef")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "operation", operation, "resource",
                resource, "parameters", parameters, "businessSemanticsRef", businessSemanticsRef);
    }

    @Override
    public String toString() {
        return "RefundIntent[redacted]";
    }
}
