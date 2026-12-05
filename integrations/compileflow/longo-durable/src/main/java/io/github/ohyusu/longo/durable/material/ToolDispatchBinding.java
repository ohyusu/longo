package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Captured original Tool continuation binding. No caller-supplied value creates CF invocation authority.
 * @hidden
 */
public record ToolDispatchBinding(OccurrenceRef occurrenceRef, String preparedCallRef, String stepMaterialRef,
        TurnRef turnRef, String toolBindingId, String sourceToolCallId) {
    /**
     * Captures the original Tool continuation's exact joins; construction creates no native invocation authority.
     *
     * @param occurrenceRef original native Run and Effect occurrence
     * @param preparedCallRef digest of the original prepared call
     * @param stepMaterialRef digest of its original materialized Step
     * @param turnRef Session Turn owning this Tool continuation
     * @param toolBindingId published Tool binding selected by the original Step
     * @param sourceToolCallId original provider Tool-call identity
     */
    public ToolDispatchBinding {
        Objects.requireNonNull(occurrenceRef);
        Objects.requireNonNull(turnRef);
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        stepMaterialRef = WireScalars.digest(stepMaterialRef, "stepMaterialRef");
        toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
        sourceToolCallId = MaterialValues.text(sourceToolCallId, 1, 256, "sourceToolCallId");
    }

    @Override
    public String toString() {
        return "ToolDispatchBinding[redacted]";
    }
}
