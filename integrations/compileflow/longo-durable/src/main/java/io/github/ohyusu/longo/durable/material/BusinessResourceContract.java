package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** A fixed business destination and receipt namespace; no model argument can replace these identities. @hidden */
public record BusinessResourceContract(ImplementationDescriptor resolver, SchemaContent contract, String credentialSlot,
        String resourceKind, String resourceId, String businessScope) implements ResourceContract {
    public BusinessResourceContract {
        Objects.requireNonNull(resolver); Objects.requireNonNull(contract);
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        resourceKind = WireScalars.opaqueRef(resourceKind, "resourceKind");
        resourceId = WireScalars.opaqueRef(resourceId, "resourceId");
        // Use exactly the existing receipt key domain, without trimming or normalizing it.
        businessScope = new BusinessOperation(businessScope, resourceId, "validation",
                "0".repeat(64)).scope();
    }
    public String kind() { return "BUSINESS_RECEIPT_TARGET_V1"; }
    static BusinessResourceContract from(RawJsonValue input) {
        var names = Set.of("kind", "resolver", "contract", "credentialSlot", "resourceKind", "resourceId", "businessScope");
        var f = MaterialValues.object(input, names);
        MaterialValues.same("BUSINESS_RECEIPT_TARGET_V1", MaterialValues.string(f.get("kind")), "business resource kind");
        return new BusinessResourceContract(ImplementationDescriptor.from(f.get("resolver")), SchemaContent.from(f.get("contract")),
                MaterialValues.string(f.get("credentialSlot")), MaterialValues.string(f.get("resourceKind")),
                MaterialValues.string(f.get("resourceId")), MaterialValues.string(f.get("businessScope")));
    }
    Map<String, Object> fields() {
        return MaterialValues.fields("kind", kind(), "resolver", resolver, "contract", contract,
                "credentialSlot", credentialSlot, "resourceKind", resourceKind, "resourceId", resourceId,
                "businessScope", businessScope);
    }
    @Override public String toString() { return "BusinessResourceContract[redacted]"; }
}
