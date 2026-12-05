package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Original approved business intent. Its shape never establishes adapter honesty or current permission.
 * The exact input, resource and stable business identity are immutable across recovery.
 * @hidden
 */
public record PreparedBusinessOperation(PreparedOperationSource source, TargetResource resource,
        BusinessOperation operation, String finalInput) implements PreparedOperation {
    public static final String SCHEMA = "cfa.prepared-business-operation/1";
    public static final String KIND = "BUSINESS_QUERYABLE_WRITE";
    public static final String RECOVERY_KIND = "QUERY_ORIGINAL_PERMANENT_RECEIPT";
    public static final int MAX_INPUT_BYTES = 32_768;
    private static final Set<String> FIELDS = Set.of("schema", "kind", "source", "resource", "operation",
            "finalInput", "effectKind", "recoveryKind");

    public PreparedBusinessOperation {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(operation, "operation");
        finalInput = WireScalars.unicode(finalInput, "finalInput", MAX_INPUT_BYTES);
        byte[] bytes = finalInput.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_INPUT_BYTES) throw MaterialValues.invalid("business input size");
        StrictJsonReader.read(bytes, MAX_INPUT_BYTES);
        MaterialJoins.verifyBlob(source.sourceInput().content(), bytes);
        MaterialValues.same(resource.resourceId(), operation.resourceKey(), "business resource identity");
        MaterialValues.same(BusinessOperation.digest(operation.scope(), operation.resourceKey(),
                operation.businessKey(), source.toolBindingId(), "Json", finalInput), operation.intentDigest(),
                "exact final business intent");
    }

    public String schema() { return SCHEMA; }
    public String kind() { return KIND; }
    public String effectKind() { return "WRITE"; }
    public String recoveryKind() { return RECOVERY_KIND; }
    @Override public CanonicalMaterial value() { return MaterialValues.encode(fields()); }

    public static PreparedBusinessOperation read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, PreparedBusinessOperation::from);
    }

    static PreparedBusinessOperation from(RawJsonValue input) {
        var f = MaterialValues.object(input, FIELDS);
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "business schema");
        MaterialValues.same(KIND, MaterialValues.string(f.get("kind")), "business kind");
        MaterialValues.same("WRITE", MaterialValues.string(f.get("effectKind")), "business effect");
        MaterialValues.same(RECOVERY_KIND, MaterialValues.string(f.get("recoveryKind")), "business recovery");
        var names = Set.of("scope", "resourceKey", "businessKey", "intentDigest");
        var o = MaterialValues.object(f.get("operation"), names, names);
        return new PreparedBusinessOperation(PreparedOperationSource.from(f.get("source")),
                TargetResource.from(f.get("resource")), new BusinessOperation(MaterialValues.string(o.get("scope")),
                MaterialValues.string(o.get("resourceKey")), MaterialValues.string(o.get("businessKey")),
                MaterialValues.string(o.get("intentDigest"))), MaterialValues.string(f.get("finalInput")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", schema(), "kind", kind(), "source", source.fields(),
                "resource", resource, "operation", MaterialValues.fields("scope", operation.scope(),
                "resourceKey", operation.resourceKey(), "businessKey", operation.businessKey(),
                "intentDigest", operation.intentDigest()), "finalInput", finalInput,
                "effectKind", effectKind(), "recoveryKind", recoveryKind());
    }

    @Override public String toString() { return "PreparedBusinessOperation[redacted]"; }
}
