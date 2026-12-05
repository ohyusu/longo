package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Trusted execution-domain declaration; actual original Session resources are resolved by its registry. @hidden */
public record WorkspaceResourceContract(ImplementationDescriptor resolver, SchemaContent contract, String executionDomainRef)
        implements ResourceContract {
    public WorkspaceResourceContract {
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(contract, "contract");
        executionDomainRef = WireScalars.digest(executionDomainRef, "executionDomainRef");
    }

    public String kind() { return "WORKSPACE_RESOURCE_V1"; }

    public static WorkspaceResourceContract read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, WorkspaceResourceContract::from);
    }

    static WorkspaceResourceContract from(RawJsonValue input) {
        var names = Set.of("kind", "resolver", "contract", "executionDomainRef");
        var f = MaterialValues.object(input, names);
        MaterialValues.same("WORKSPACE_RESOURCE_V1", MaterialValues.string(f.get("kind")), "kind");
        return new WorkspaceResourceContract(ImplementationDescriptor.from(f.get("resolver")),
                SchemaContent.from(f.get("contract")), MaterialValues.string(f.get("executionDomainRef")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", kind(), "resolver", resolver, "contract", contract,
                "executionDomainRef", executionDomainRef);
    }

    @Override public String toString() { return "WorkspaceResourceContract[redacted]"; }
}
