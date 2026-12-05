package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.durable.material.CredentialRef;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.Map;
import java.util.Set;

final class ReleaseSpecJson {
    private ReleaseSpecJson() {
    }

    static Map<String, Object> scope(ScopeContext value) {
        return Map.of("authorityId", value.authorityId(), "tenantId", value.tenantId(), "applicationId",
                value.applicationId());
    }

    static Map<String, Object> credential(CredentialRef value) {
        return Map.of("authorityId", value.authorityId(), "logicalId", value.logicalId());
    }

    static Map<String, RawJsonValue> object(RawJsonValue value, Set<String> fields) {
        if (!(value instanceof RawJsonValue.ObjectValue object) || !object.members().keySet().equals(fields)) {
            throw invalid();
        }
        return object.members();
    }

    static String string(Map<String, RawJsonValue> value, String name) {
        if (!(value.get(name) instanceof RawJsonValue.StringValue string)) {
            throw invalid();
        }
        return string.value();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid application definition");
    }
}
