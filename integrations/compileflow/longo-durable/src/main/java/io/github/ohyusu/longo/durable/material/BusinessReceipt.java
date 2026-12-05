package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.util.*;

/**
 * Permanent target-owned evidence for one exact business operation. Construction and decoding
 * check bytes and identity only; the original target transaction and registered adapter establish provenance.
 * No Run, attempt, current actor or observation time participates in this receipt's identity.
 * @hidden
 */
public record BusinessReceipt(TargetResource resource, BusinessOperation operation, Knowledge knowledge,
        ToolResult result) implements Material {
    public static final String SCHEMA = "cfa.business-receipt/1";
    public static final int MAX_RESULT_BYTES = 65_536;
    /** Reserved for the Managed bridge after receipt validation and durable retention. */
    public static final String REFERENCE_METADATA_KEY = "cfa.businessReceiptRef";
    private static final Set<String> FIELDS =
            Set.of("schema", "resource", "operation", "knowledge", "result", "resultDigest");

    /** Independent target knowledge; handler success or acknowledgement cannot select this value. */
    public enum Knowledge { APPLIED, NOT_APPLIED, UNKNOWN }

    public BusinessReceipt {
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(knowledge, "knowledge");
        Objects.requireNonNull(result, "result");
        MaterialValues.same(resource.resourceId(), operation.resourceKey(), "receipt business resource");
        if (result.outcome() == ToolResult.Outcome.UNKNOWN
                || result.admission() != ToolResult.ResultAdmission.NOT_APPLICABLE
                || result.metadata().containsKey(REFERENCE_METADATA_KEY)) {
            throw MaterialValues.invalid("receipt requires the original known pre-admission result");
        }
        encodedResult(result); // Bound exact payload, all parts and metadata before a target transaction commits it.
        var referenced = new LinkedHashMap<>(result.metadata());
        referenced.put(REFERENCE_METADATA_KEY, "sha256:" + "0".repeat(64));
        // Reserve bridge metadata capacity using the actual ToolResult contract before the target can commit.
        ToolResult.restore(result.outcome(), result.admission(), result.disposition(), result.payload(),
                result.errorCode(), result.admissionCode(), referenced);
    }

    @Override public String schema() { return SCHEMA; }
    @Override public CanonicalMaterial value() { return MaterialValues.encode(fields()); }
    public byte[] resultBytes() { return encodedResult(result).bytes(); }
    public String resultDigest() { return encodedResult(result).digest(); }

    public static BusinessReceipt read(byte[] bytes) { return read(bytes, null); }
    public static BusinessReceipt read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, BusinessReceipt::from);
    }

    /** Checks an exact original handler result; runtime admission is deliberately a separate fact. */
    public void requireResult(ToolResult original) {
        if (!Arrays.equals(resultBytes(), encodedResult(Objects.requireNonNull(original)).bytes()))
            throw MaterialValues.invalid("receipt original result");
    }

    static BusinessReceipt from(RawJsonValue input) {
        var fields = MaterialValues.object(input, FIELDS);
        MaterialValues.same(SCHEMA, MaterialValues.string(fields.get("schema")), "business receipt schema");
        var names = Set.of("scope", "resourceKey", "businessKey", "intentDigest");
        var op = MaterialValues.object(fields.get("operation"), names);
        var value = new BusinessReceipt(TargetResource.from(fields.get("resource")),
                new BusinessOperation(MaterialValues.string(op.get("scope")), MaterialValues.string(op.get("resourceKey")),
                        MaterialValues.string(op.get("businessKey")), MaterialValues.string(op.get("intentDigest"))),
                Knowledge.valueOf(MaterialValues.string(fields.get("knowledge"))),
                AgentObservationCodec.decodeToolResult(resultValue(fields.get("result"))));
        MaterialValues.same(value.resultDigest(), MaterialValues.string(fields.get("resultDigest")), "receipt result digest");
        return value;
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "resource", resource,
                "operation", MaterialValues.fields("scope", operation.scope(), "resourceKey", operation.resourceKey(),
                        "businessKey", operation.businessKey(), "intentDigest", operation.intentDigest()),
                "knowledge", knowledge, "result", AgentObservationCodec.encodeToolResult(result),
                "resultDigest", resultDigest());
    }

    private static CanonicalMaterial encodedResult(ToolResult result) {
        return InternalMaterialCodec.encode(AgentObservationCodec.encodeToolResult(result), MAX_RESULT_BYTES);
    }

    /** The existing ToolResult codec has only exact strings, objects and arrays; no coercions or reflection. */
    private static Object resultValue(RawJsonValue value) {
        if (value instanceof RawJsonValue.StringValue text) return text.value();
        if (value instanceof RawJsonValue.ArrayValue array) return array.elements().stream().map(BusinessReceipt::resultValue).toList();
        if (value instanceof RawJsonValue.ObjectValue object) {
            Map<String, Object> fields = new LinkedHashMap<>();
            object.members().forEach((name, member) -> fields.put(name, resultValue(member)));
            return Collections.unmodifiableMap(fields);
        }
        throw MaterialValues.invalid("business receipt result primitive");
    }

    @Override public String toString() { return "BusinessReceipt[redacted]"; }
}
