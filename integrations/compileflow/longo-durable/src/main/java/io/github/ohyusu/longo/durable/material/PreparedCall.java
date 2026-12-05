package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.*;

/** @hidden */
public record PreparedCall(PreparedOperationSource source, RefundParameters finalParameters,
        TargetResource resource, BusinessOperationIdentity operation, String sqlTemplateRef) implements PreparedOperation {
    public static final String SCHEMA = "compileflow-agent.prepared-call/v1";
    private static final Set<String> FIELDS = Set.of("schema", "kind", "source", "finalParameters", "resource",
            "operation", "sqlTemplateRef", "effectKind", "recoveryKind");

    public String schema() {
        return SCHEMA;
    }

    public String kind() {
        return "PG_REFUND_EXACT";
    }

    public String effectKind() {
        return "WRITE";
    }

    public String recoveryKind() {
        return "QUERY_ORIGINAL_PERMANENT_RECEIPT";
    }

    /**
     * Freezes a refund proposal with its original source and target identities.
     * Validates local joins and time order; adoption and current target authorization remain separate checks.
     *
     * @param source exact original causal identity, with JSON arguments of at most 4,096 bytes
     * @param finalParameters resolved CNY amount and expected version for the exact order
     * @param resource original order in the target authority's configured domain
     * @param operation original business key joined to its exact refund intent
     * @param sqlTemplateRef digest of the exact ordered SQL mutation template bytes
     */
    public PreparedCall {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(finalParameters, "finalParameters");
        Objects.requireNonNull(resource, "resource");
        MaterialValues.same("ORDER", resource.kind(), "refund resource kind");
        Objects.requireNonNull(operation, "operation");
        sqlTemplateRef = WireScalars.digest(sqlTemplateRef, "sqlTemplateRef");
        MaterialValues.same(resource.resourceId(), finalParameters.orderId(), "refund resource");
        MaterialValues.sameDomain(operation.identity(), resource);
        if (source.sourceInput().content().byteLength() > 4096) {
            throw MaterialValues.invalid("sourceInput size");
        }
    }

    /**
     * Reads canonical prepared refund call bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the prepared refund call
     * @return the immutable prepared refund call after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static PreparedCall read(byte[] bytes) {
        return MaterialValues.read(bytes, null, PreparedCall::from);
    }

    /**
     * Reads and optionally checks the digest of canonical prepared refund call bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the prepared refund call
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable prepared refund call after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static PreparedCall read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, PreparedCall::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static PreparedCall from(RawJsonValue input) {
        var f = MaterialValues.object(input, FIELDS);
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        MaterialValues.same("PG_REFUND_EXACT", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("WRITE", MaterialValues.string(f.get("effectKind")), "effectKind");
        MaterialValues.same("QUERY_ORIGINAL_PERMANENT_RECEIPT", MaterialValues.string(f.get("recoveryKind")),
                "recoveryKind");
        return new PreparedCall(PreparedOperationSource.from(f.get("source")),
                RefundParameters.from(f.get("finalParameters")), TargetResource.from(f.get("resource")),
                BusinessOperationIdentity.from(f.get("operation")), MaterialValues.string(f.get("sqlTemplateRef")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "kind", kind(), "source", source.fields(),
                "finalParameters", finalParameters, "resource", resource, "operation", operation,
                "sqlTemplateRef", sqlTemplateRef, "effectKind", effectKind(), "recoveryKind", recoveryKind());
    }

    @Override
    public String toString() {
        return "PreparedCall[redacted]";
    }
}
