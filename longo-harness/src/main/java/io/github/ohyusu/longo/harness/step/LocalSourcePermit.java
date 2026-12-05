package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.core.interpreter.RunStepAuthority;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import java.util.List;
/** Exact Step owner rechecks sources at actual causal boundaries. No network under its fence. @hidden */
public interface LocalSourcePermit extends RunStepAuthority {
    /** Original causal append boundary at which the Step owner rechecks source authority. */
    enum CausalBoundary {
        /** A Tool intention is about to be appended. */
        TOOL_INTENT,
        /** A final result is about to be appended. */
        FINAL,
        /** A continuation is about to be appended. */
        CONTINUATION
    }
    /**
     * Rechecks the bound Step's source authority for this exact Tool admission.
     * Implementations must not perform network work while holding the owner fence.
     *
     * @param invocation original Tool invocation being admitted
     * @param context execution context of that invocation
     * @return the owner's admission decision at this boundary
     */
    AdmissionDecision admitTool(ToolInvocation invocation, ToolExecutionContext context);
    /**
     * Rechecks the original source selection immediately before a causal append.
     *
     * @param boundary kind of original causal boundary
     * @param entries original Session entries proposed for that append
     * @return the owner's decision; the caller remains responsible for the actual append
     */
    AdmissionDecision beforeCausalAppend(CausalBoundary boundary, List<SessionEntry> entries);
    /**
     * Returns the exact source references bound to this Step permit.
     *
     * @return the original typed Step source evidence
     */
    StepSourceEvidence sourceEvidence();
}
