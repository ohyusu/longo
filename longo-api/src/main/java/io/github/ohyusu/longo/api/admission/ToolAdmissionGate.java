package io.github.ohyusu.longo.api.admission;

import java.util.concurrent.CompletionStage;

/**
 * Single host boundary evaluated after exact Tool validation during batch
 * preflight, before any executable handler in the batch can be dispatched.
 * It is not a middleware chain.
 *
 * <p>An accepted decision admits the validated invocation; it is not a lease
 * on a mutable external resource. A host requiring current resource authority
 * must enforce it at the actual effect boundary. Do not treat batch preflight
 * as proof that authorization remains valid throughout dispatch.</p>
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
