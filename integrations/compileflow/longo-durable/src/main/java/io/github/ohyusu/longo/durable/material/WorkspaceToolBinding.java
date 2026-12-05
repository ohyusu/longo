package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Fixed first-party Workspace operations. A declaration never authorizes resource access. @hidden */
public record WorkspaceToolBinding(Operation operation, SchemaContent contract, ImplementationDescriptor implementation,
        ImplementationDescriptor prepareImplementation, ImplementationDescriptor observeImplementation, SchemaContent inputSchema,
        SchemaContent outputSchema, String resourceSlot) implements ToolBinding {
    public enum Operation { MUTATION, COMMAND }

    public WorkspaceToolBinding {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(contract, "contract");
        Objects.requireNonNull(implementation, "implementation");
        Objects.requireNonNull(prepareImplementation, "prepareImplementation");
        Objects.requireNonNull(observeImplementation, "observeImplementation");
        Objects.requireNonNull(inputSchema, "inputSchema");
        Objects.requireNonNull(outputSchema, "outputSchema");
        resourceSlot = WireScalars.opaqueRef(resourceSlot, "resourceSlot");
    }

    public String kind() { return "WORKSPACE_" + operation.name(); }
    public String effectKind() { return "WRITE"; }
    public String recoveryKind() { return "OBSERVE_ORIGINAL_ATTEMPT"; }

    public static WorkspaceToolBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, WorkspaceToolBinding::from);
    }

    static WorkspaceToolBinding from(RawJsonValue input) {
        var names = Set.of("kind", "contract", "implementation", "prepareImplementation", "observeImplementation",
                "inputSchema", "outputSchema", "resourceSlot", "effectKind", "recoveryKind");
        var f = MaterialValues.object(input, names);
        Operation operation = switch (MaterialValues.string(f.get("kind"))) {
            case "WORKSPACE_MUTATION" -> Operation.MUTATION;
            case "WORKSPACE_COMMAND" -> Operation.COMMAND;
            default -> throw MaterialValues.invalid("Workspace Tool kind");
        };
        MaterialValues.same("WRITE", MaterialValues.string(f.get("effectKind")), "effectKind");
        MaterialValues.same("OBSERVE_ORIGINAL_ATTEMPT", MaterialValues.string(f.get("recoveryKind")), "recoveryKind");
        return new WorkspaceToolBinding(operation, SchemaContent.from(f.get("contract")),
                ImplementationDescriptor.from(f.get("implementation")), ImplementationDescriptor.from(f.get("prepareImplementation")),
                ImplementationDescriptor.from(f.get("observeImplementation")), SchemaContent.from(f.get("inputSchema")),
                SchemaContent.from(f.get("outputSchema")), MaterialValues.string(f.get("resourceSlot")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", kind(), "contract", contract, "implementation", implementation,
                "prepareImplementation", prepareImplementation, "observeImplementation", observeImplementation,
                "inputSchema", inputSchema, "outputSchema", outputSchema, "resourceSlot", resourceSlot,
                "effectKind", effectKind(), "recoveryKind", recoveryKind());
    }

    @Override public String toString() { return "WorkspaceToolBinding[redacted]"; }
}
