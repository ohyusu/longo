package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.material.BusinessReceipt;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.util.LinkedHashMap;
import java.util.Objects;

/** One explicit bridge between the fixed target result and the existing runtime's result-admission transformations. */
final class BusinessReceiptResults {
    private BusinessReceiptResults() {}

    static void requireUnreferenced(ToolResult original) {
        if (original.metadata().containsKey(BusinessReceipt.REFERENCE_METADATA_KEY))
            throw new IllegalArgumentException("Target result cannot supply a Managed business receipt reference");
    }

    /** Pure encoding only; callers must verify and durably retain the target receipt before using this result. */
    static ToolResult referenced(BusinessReceipt receipt) {
        ToolResult original = Objects.requireNonNull(receipt).result();
        requireUnreferenced(original);
        var metadata = new LinkedHashMap<>(original.metadata());
        metadata.put(BusinessReceipt.REFERENCE_METADATA_KEY, receipt.digest());
        return ToolResult.restore(original.outcome(), original.admission(), original.disposition(), original.payload(),
                original.errorCode(), original.admissionCode(), metadata);
    }

    static void verifyObservation(BusinessReceipt receipt, ToolResult observed) {
        ToolResult expected = referenced(receipt);
        expected = switch (observed.admission()) {
            case NOT_APPLICABLE -> expected;
            case ACCEPTED -> ToolResult.accepted(expected);
            // Result rejection intentionally replaces model-visible payload; target effect evidence remains original.
            case REJECTED -> ToolResult.rejected(expected, observed.admissionCode(), observed.requireTextOnly());
        };
        if (!AgentObservationCodec.encodeToolResult(expected).equals(AgentObservationCodec.encodeToolResult(observed)))
            throw new IllegalArgumentException("Observed Tool result differs from the retained target receipt");
    }
}
