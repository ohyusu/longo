package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Exact registered resource relationship; carries no client-selected filesystem path. @hidden */
public record WorkspaceTarget(SessionRef sessionRef, String storeId, String resourceOperationId,
        String planDigest, String executionDomainRef) {
    private static final Set<String> FIELDS = Set.of("sessionRef", "storeId", "resourceOperationId", "planDigest", "executionDomainRef");
    public WorkspaceTarget {
        Objects.requireNonNull(sessionRef, "sessionRef");
        storeId = canonicalUuid(storeId);
        resourceOperationId = canonicalUuid(resourceOperationId);
        planDigest = WireScalars.digest(planDigest, "planDigest");
        executionDomainRef = WireScalars.digest(executionDomainRef, "executionDomainRef");
    }
    private static String canonicalUuid(String value) {
        if (!UUID.fromString(value).toString().equals(value)) throw MaterialValues.invalid("canonical resource identity");
        return value;
    }
    static WorkspaceTarget from(RawJsonValue input) {
        var f = MaterialValues.object(input, FIELDS);
        return new WorkspaceTarget(MaterialValues.sessionRef(f.get("sessionRef")), MaterialValues.string(f.get("storeId")),
                MaterialValues.string(f.get("resourceOperationId")), MaterialValues.string(f.get("planDigest")),
                MaterialValues.string(f.get("executionDomainRef")));
    }
    Map<String, Object> fields() {
        return MaterialValues.fields("sessionRef", sessionRef, "storeId", storeId, "resourceOperationId", resourceOperationId,
                "planDigest", planDigest, "executionDomainRef", executionDomainRef);
    }
    @Override public String toString() { return "WorkspaceTarget[redacted]"; }
}
