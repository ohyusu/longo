package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record BudgetEvidence(String budgetAuthorityId, String budgetRootId, String reservationId, Instant deadlineAt) {
    public String kind() {
        return "TOOL_CALL_RESERVATION";
    }

    public String units() {
        return "1";
    }

    public BudgetEvidence {
        budgetAuthorityId = WireScalars.opaqueRef(budgetAuthorityId, "budgetAuthorityId");
        budgetRootId = WireScalars.opaqueRef(budgetRootId, "budgetRootId");
        reservationId = WireScalars.opaqueRef(reservationId, "reservationId");
        deadlineAt = MaterialValues.instant(deadlineAt);
    }

    /**
     * Decodes canonical tool-call reservation evidence; noncanonical encodings are rejected.
     *
     * @param bytes exact canonical JSON bytes
     * @return validated reservation identity and deadline; no budget is reserved by decoding
     */
    public static BudgetEvidence read(byte[] bytes) {
        return MaterialValues.read(bytes, null, BudgetEvidence::from);
    }

    /**
     * Decodes canonical tool-call reservation evidence and optionally verifies its digest.
     *
     * @param bytes exact canonical JSON bytes
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated reservation identity and deadline; no budget is reserved by decoding
     */
    public static BudgetEvidence read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, BudgetEvidence::from);
    }

    static BudgetEvidence from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("kind", "budgetAuthorityId", "budgetRootId", "reservationId", "units", "deadlineAt"));
        MaterialValues.same("TOOL_CALL_RESERVATION", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("1", MaterialValues.string(f.get("units")), "units");
        return new BudgetEvidence(MaterialValues.string(f.get("budgetAuthorityId")),
                MaterialValues.string(f.get("budgetRootId")), MaterialValues.string(f.get("reservationId")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("deadlineAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "TOOL_CALL_RESERVATION", "budgetAuthorityId", budgetAuthorityId,
                "budgetRootId", budgetRootId, "reservationId", reservationId, "units", "1", "deadlineAt", deadlineAt);
    }

    @Override
    public String toString() {
        return "BudgetEvidence[redacted]";
    }
}
