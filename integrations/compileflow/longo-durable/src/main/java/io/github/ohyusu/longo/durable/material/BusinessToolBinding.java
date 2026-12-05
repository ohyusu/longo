package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Explicit original-receipt business adapter declaration; publication is separate from qualification. @hidden */
public record BusinessToolBinding(SchemaContent contract, ImplementationDescriptor implementation,
        ImplementationDescriptor prepareImplementation, ImplementationDescriptor queryImplementation, SchemaContent inputSchema,
        SchemaContent outputSchema, String resourceSlot, String credentialSlot) implements ToolBinding {
    public BusinessToolBinding {
        Objects.requireNonNull(contract); Objects.requireNonNull(implementation);
        Objects.requireNonNull(prepareImplementation); Objects.requireNonNull(queryImplementation);
        Objects.requireNonNull(inputSchema); Objects.requireNonNull(outputSchema);
        resourceSlot = WireScalars.opaqueRef(resourceSlot, "resourceSlot");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
    }
    public String kind() { return PreparedBusinessOperation.KIND; }
    public String effectKind() { return "WRITE"; }
    public String recoveryKind() { return PreparedBusinessOperation.RECOVERY_KIND; }

    static BusinessToolBinding from(RawJsonValue input) {
        var names = Set.of("kind", "contract", "implementation", "prepareImplementation", "queryImplementation",
                "inputSchema", "outputSchema", "resourceSlot", "credentialSlot", "effectKind", "recoveryKind");
        var f = MaterialValues.object(input, names);
        MaterialValues.same(PreparedBusinessOperation.KIND, MaterialValues.string(f.get("kind")), "business Tool kind");
        MaterialValues.same("WRITE", MaterialValues.string(f.get("effectKind")), "business effect");
        MaterialValues.same(PreparedBusinessOperation.RECOVERY_KIND, MaterialValues.string(f.get("recoveryKind")), "business recovery");
        return new BusinessToolBinding(SchemaContent.from(f.get("contract")), ImplementationDescriptor.from(f.get("implementation")),
                ImplementationDescriptor.from(f.get("prepareImplementation")), ImplementationDescriptor.from(f.get("queryImplementation")),
                SchemaContent.from(f.get("inputSchema")), SchemaContent.from(f.get("outputSchema")),
                MaterialValues.string(f.get("resourceSlot")), MaterialValues.string(f.get("credentialSlot")));
    }
    Map<String, Object> fields() {
        return MaterialValues.fields("kind", kind(), "contract", contract, "implementation", implementation,
                "prepareImplementation", prepareImplementation, "queryImplementation", queryImplementation,
                "inputSchema", inputSchema, "outputSchema", outputSchema, "resourceSlot", resourceSlot,
                "credentialSlot", credentialSlot, "effectKind", effectKind(), "recoveryKind", recoveryKind());
    }
    @Override public String toString() { return "BusinessToolBinding[redacted]"; }
}
