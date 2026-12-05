package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Original causal identity shared by prepared operations; references still require authority joins. @hidden */
public record PreparedOperationSource(TurnRef turnRef, CommandRef submitCommandRef, OccurrenceRef occurrenceRef,
        String stepMaterialRef, String commandTrustRef, String sessionBindingRef, String releaseRef,
        String sourceToolCallId, String toolBindingId, SchemaContent sourceInput, String resourceBindingId,
        String approvalPolicyRef, Instant preparedAt, Instant expiresAt, long sourceVisibilityRevision) {
    private static final Set<String> FIELDS = Set.of("turnRef", "submitCommandRef", "occurrenceRef", "stepMaterialRef",
            "commandTrustRef", "sessionBindingRef", "releaseRef", "sourceToolCallId", "toolBindingId", "sourceInput",
            "resourceBindingId", "approvalPolicyRef", "preparedAt", "expiresAt", "sourceVisibilityRevision");

    public PreparedOperationSource {
        Objects.requireNonNull(turnRef, "turnRef");
        Objects.requireNonNull(submitCommandRef, "submitCommandRef");
        Objects.requireNonNull(occurrenceRef, "occurrenceRef");
        stepMaterialRef = WireScalars.digest(stepMaterialRef, "stepMaterialRef");
        commandTrustRef = WireScalars.digest(commandTrustRef, "commandTrustRef");
        sessionBindingRef = WireScalars.digest(sessionBindingRef, "sessionBindingRef");
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        sourceToolCallId = MaterialValues.text(sourceToolCallId, 1, 256, "sourceToolCallId");
        toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
        Objects.requireNonNull(sourceInput, "sourceInput");
        resourceBindingId = WireScalars.opaqueRef(resourceBindingId, "resourceBindingId");
        approvalPolicyRef = WireScalars.digest(approvalPolicyRef, "approvalPolicyRef");
        preparedAt = MaterialValues.instant(preparedAt);
        expiresAt = MaterialValues.instant(expiresAt);
        sourceVisibilityRevision = WireScalars.wideUInt(sourceVisibilityRevision, "sourceVisibilityRevision");
        MaterialValues.same(turnRef.sessionRef().scope(), submitCommandRef.scope(), "submit scope");
        if (!preparedAt.isBefore(expiresAt)) throw MaterialValues.invalid("prepared deadline");
    }

    static PreparedOperationSource from(RawJsonValue input) {
        var f = MaterialValues.object(input, FIELDS);
        return new PreparedOperationSource(MaterialValues.turnRef(f.get("turnRef")),
                MaterialValues.commandRef(f.get("submitCommandRef")), OccurrenceRef.from(f.get("occurrenceRef")),
                MaterialValues.string(f.get("stepMaterialRef")), MaterialValues.string(f.get("commandTrustRef")),
                MaterialValues.string(f.get("sessionBindingRef")), MaterialValues.string(f.get("releaseRef")),
                MaterialValues.string(f.get("sourceToolCallId")), MaterialValues.string(f.get("toolBindingId")),
                SchemaContent.from(f.get("sourceInput")), MaterialValues.string(f.get("resourceBindingId")),
                MaterialValues.string(f.get("approvalPolicyRef")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("preparedAt"))),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("expiresAt"))),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("sourceVisibilityRevision")), "sourceVisibilityRevision"));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("turnRef", turnRef, "submitCommandRef", submitCommandRef,
                "occurrenceRef", occurrenceRef, "stepMaterialRef", stepMaterialRef, "commandTrustRef", commandTrustRef,
                "sessionBindingRef", sessionBindingRef, "releaseRef", releaseRef, "sourceToolCallId", sourceToolCallId,
                "toolBindingId", toolBindingId, "sourceInput", sourceInput, "resourceBindingId", resourceBindingId,
                "approvalPolicyRef", approvalPolicyRef, "preparedAt", preparedAt, "expiresAt", expiresAt,
                "sourceVisibilityRevision", sourceVisibilityRevision);
    }

    @Override public String toString() { return "PreparedOperationSource[redacted]"; }
}
