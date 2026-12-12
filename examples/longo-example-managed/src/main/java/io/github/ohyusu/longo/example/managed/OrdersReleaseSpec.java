package io.github.ohyusu.longo.example.managed;

import static io.github.ohyusu.longo.example.managed.ReleaseSpecJson.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.CredentialRef;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Immutable, non-secret authoring input. These exact bytes are the published definition.
 */
public record OrdersReleaseSpec(String definitionVersion, String instructions, ScopeContext source, ScopeContext target,
        String accountId, String operationNamespace, ManagedModelSpec model, CredentialRef targetBroker,
        long modelResponseWindowMillis, long toolTimeoutMillis, long approvalWindowMillis) {
    public static final String SCHEMA = "cfa.example.orders-release-spec/v1";
    public static final int MAX_BYTES = 65_536;

    public OrdersReleaseSpec {
        definitionVersion = WireScalars.opaqueRef(definitionVersion, "definitionVersion");
        instructions = text(instructions, 32_768);
        source = Objects.requireNonNull(source);
        target = Objects.requireNonNull(target);
        if (!source.tenantId().equals(target.tenantId()) || !source.applicationId().equals(target.applicationId())) {
            throw new IllegalArgumentException("Source and target must share the same tenant and application");
        }
        accountId = WireScalars.opaqueRef(accountId, "accountId");
        operationNamespace = WireScalars.opaqueRef(operationNamespace, "operationNamespace");
        model = Objects.requireNonNull(model);
        targetBroker = Objects.requireNonNull(targetBroker);
        bound(modelResponseWindowMillis, 600_000);
        bound(toolTimeoutMillis, 300_000);
        bound(approvalWindowMillis, 86_400_000);
    }

    public byte[] bytes() {
        Map<String, Object> value = new TreeMap<>();
        value.put("schema", SCHEMA);
        value.put("definitionVersion", definitionVersion);
        value.put("instructions", instructions);
        value.put("source", scope(source));
        value.put("target", scope(target));
        value.put("accountId", accountId);
        value.put("operationNamespace", operationNamespace);
        value.put("model",
                Map.of("endpointUri", model.endpointUri(), "modelId", model.modelId(), "endpointAuthorityId",
                        model.endpointAuthorityId(), "accountId", model.accountId(), "credential",
                        credential(model.credential())));
        value.put("targetBroker", credential(targetBroker));
        value.put("modelResponseWindowMillis", Long.toString(modelResponseWindowMillis));
        value.put("toolTimeoutMillis", Long.toString(toolTimeoutMillis));
        value.put("approvalWindowMillis", Long.toString(approvalWindowMillis));
        return InternalMaterialCodec.encode(value, MAX_BYTES).bytes();
    }

    public static OrdersReleaseSpec read(byte[] bytes) {
        var value = object(StrictJsonReader.read(bytes, MAX_BYTES).root(),
                Set.of("schema", "definitionVersion", "instructions", "source", "target", "accountId",
                        "operationNamespace", "model", "targetBroker", "modelResponseWindowMillis", "toolTimeoutMillis",
                        "approvalWindowMillis"));
        if (!SCHEMA.equals(string(value, "schema"))) {
            throw invalid();
        }
        var model = object(value.get("model"),
                Set.of("endpointUri", "modelId", "endpointAuthorityId", "accountId", "credential"));
        OrdersReleaseSpec result = new OrdersReleaseSpec(string(value, "definitionVersion"),
                string(value, "instructions"), decodeScope(value.get("source")), decodeScope(value.get("target")),
                string(value, "accountId"), string(value, "operationNamespace"),
                new ManagedModelSpec(string(model, "endpointUri"), string(model, "modelId"),
                        string(model, "endpointAuthorityId"), string(model, "accountId"),
                        decodeCredential(model.get("credential"))), decodeCredential(value.get("targetBroker")),
                count(value, "modelResponseWindowMillis"), count(value, "toolTimeoutMillis"),
                count(value, "approvalWindowMillis"));
        if (!Arrays.equals(bytes, result.bytes())) {
            throw invalid();
        }
        return result;
    }

    private static ScopeContext decodeScope(RawJsonValue value) {
        var fields = object(value, Set.of("authorityId", "tenantId", "applicationId"));
        return new ScopeContext(string(fields, "authorityId"), string(fields, "tenantId"),
                string(fields, "applicationId"));
    }

    private static CredentialRef decodeCredential(RawJsonValue value) {
        var fields = object(value, Set.of("authorityId", "logicalId"));
        return new CredentialRef(string(fields, "authorityId"), string(fields, "logicalId"));
    }

    private static long count(Map<String, RawJsonValue> value, String name) {
        return WireScalars.parsePositiveCount(string(value, name), name);
    }

    private static void bound(long value, long maximum) {
        if (value < 1 || value > maximum) {
            throw invalid();
        }
    }

    private static String text(String value, int maximum) {
        Objects.requireNonNull(value);
        if (value.isBlank() || value.length() > maximum || value.indexOf('\0') >= 0) {
            throw invalid();
        }
        return value;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid orders Release specification");
    }

    @Override
    public String toString() {
        return "OrdersReleaseSpec[redacted]";
    }
}
