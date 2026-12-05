package io.github.ohyusu.longo.api.admission;

import java.util.concurrent.CompletionStage;

/**
 * Single host boundary evaluated after exact Tool validation and before the
 * executable handler can be dispatched. It is not a middleware chain.
 */
@FunctionalInterface
public interface ToolAdmissionGate {
    /**
     * Decides whether the exact validated Tool invocation may be dispatched.
     *
     * @param context exact validated invocation awaiting dispatch admission
     * @return asynchronous accept-or-reject decision
     */
    CompletionStage<AdmissionDecision> admit(ToolAdmissionContext context);
}
