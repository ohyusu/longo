package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record PgWriteToolBinding(SchemaContent contract, ImplementationDescriptor implementation, SchemaContent inputSchema,
        SchemaContent outputSchema, ImplementationDescriptor prepareImplementation, ImplementationDescriptor queryImplementation,
        String resourceSlot, String credentialSlot, SchemaContent businessSemantics, Blob sqlTemplate)
        implements ToolBinding {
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
     * Retains the fixed refund Tool's execution, preparation and original-receipt query bindings.
     *
     * @param contract exact Tool contract content reference
     * @param implementation implementation that performs the guarded refund transaction
     * @param inputSchema provider-visible input schema reference
     * @param outputSchema successful Tool-result content schema reference
     * @param prepareImplementation implementation that freezes the exact refund proposal
     * @param queryImplementation implementation that reads the original permanent target receipt
     * @param resourceSlot published slot selecting the target resource binding
     * @param credentialSlot published slot selecting the trusted target credential
     * @param businessSemantics schema and content reference for the exact refund semantics
     * @param sqlTemplate content reference for the ordered SQL mutation template bytes
     */
    public PgWriteToolBinding {
        contract = Objects.requireNonNull(contract, "contract");
        implementation = Objects.requireNonNull(implementation, "implementation");
        inputSchema = Objects.requireNonNull(inputSchema, "inputSchema");
        outputSchema = Objects.requireNonNull(outputSchema, "outputSchema");
        prepareImplementation = Objects.requireNonNull(prepareImplementation, "prepareImplementation");
        queryImplementation = Objects.requireNonNull(queryImplementation, "queryImplementation");
        resourceSlot = WireScalars.opaqueRef(resourceSlot, "resourceSlot");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        businessSemantics = Objects.requireNonNull(businessSemantics, "businessSemantics");
        sqlTemplate = Objects.requireNonNull(sqlTemplate, "sqlTemplate");
    }

    /**
     * Reads canonical fixed refund Tool binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the fixed refund Tool binding
     * @return the immutable fixed refund Tool binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static PgWriteToolBinding read(byte[] bytes) {
        return MaterialValues.read(bytes, null, PgWriteToolBinding::from);
    }

    /**
     * Reads and optionally checks the digest of canonical fixed refund Tool binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the fixed refund Tool binding
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable fixed refund Tool binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static PgWriteToolBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, PgWriteToolBinding::from);
    }

    static PgWriteToolBinding from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("kind", "contract", "implementation", "inputSchema", "outputSchema", "prepareImplementation",
                        "queryImplementation", "resourceSlot", "credentialSlot", "effectKind", "recoveryKind",
                        "businessSemantics", "sqlTemplate"));
        MaterialValues.same("PG_REFUND_EXACT", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("WRITE", MaterialValues.string(f.get("effectKind")), "effectKind");
        MaterialValues.same("QUERY_ORIGINAL_PERMANENT_RECEIPT", MaterialValues.string(f.get("recoveryKind")),
                "recoveryKind");
        return new PgWriteToolBinding(SchemaContent.from(f.get("contract")),
                ImplementationDescriptor.from(f.get("implementation")), SchemaContent.from(f.get("inputSchema")),
                SchemaContent.from(f.get("outputSchema")), ImplementationDescriptor.from(f.get("prepareImplementation")),
                ImplementationDescriptor.from(f.get("queryImplementation")), MaterialValues.string(f.get("resourceSlot")),
                MaterialValues.string(f.get("credentialSlot")), SchemaContent.from(f.get("businessSemantics")),
                Blob.from(f.get("sqlTemplate")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "PG_REFUND_EXACT", "contract", contract, "implementation", implementation,
                "inputSchema", inputSchema, "outputSchema", outputSchema, "prepareImplementation", prepareImplementation,
                "queryImplementation", queryImplementation, "resourceSlot", resourceSlot, "credentialSlot",
                credentialSlot, "effectKind", "WRITE", "recoveryKind", "QUERY_ORIGINAL_PERMANENT_RECEIPT",
                "businessSemantics", businessSemantics, "sqlTemplate", sqlTemplate);
    }

    @Override
    public String toString() {
        return "PgWriteToolBinding[redacted]";
    }
}
