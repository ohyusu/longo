package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.material.PreparedBusinessOperation;
import io.github.ohyusu.longo.durable.postgres.VerifiedBusinessDispatch;
import io.github.ohyusu.longo.durable.postgres.VerifiedBusinessReconciliation;
import io.github.ohyusu.longo.durable.session.TrustedOwner;

/**
 * An explicitly installed business implementation in the original published artifact closure.
 * It is trusted application code, not a sandbox. A Java interface cannot manufacture target atomicity.
 *
 * <p>The mutation and permanent receipt must share the target's business authority. Every receipt
 * query authenticates the original operation independently of current permission to issue new writes.
 * Revocation must never erase an existing receipt or turn absence into proof of non-execution.</p>
 */
public interface ManagedBusinessAdapter {
    /**
     * Pure preparation from the final exact call and original accepted submit facts.
     * No I/O, mutation, credential lookup or current-actor substitution. The stable business key
     * belongs to the business request, never a Run, ToolCall, dispatch attempt or approval click.
     * This method is never called during dispatch, receipt recovery or historical disclosure.
     */
    BusinessOperation identify(ToolCall finalCall, CommandIntentInput.Submit originalSubmit);

    /** Current permission for the exact target, original initiator, actual approver and service executor. */
    boolean permitsDispatch(VerifiedBusinessDispatch original);

    /**
     * Executes only this approved original operation. Recheck authority at every actual mutation boundary
     * if permission can change after permitsDispatch; atomically persist the operation's permanent receipt.
     * Return independent typed receipt evidence when the target can prove application or permanent rejection.
     * Missing or uncertain proof never becomes a synthetic receipt or a grant to repeat the write.
     */
    BusinessProof execute(VerifiedBusinessDispatch original, DurableEffectContext attempt);

    /** Current service permission to inspect this original receipt, separate from a new WRITE grant. */
    boolean permitsReceipt(VerifiedBusinessReconciliation original);

    /** Bounded original-version proof query. Never execute, reserve, retry or derive a replacement identity. */
    BusinessProof queryReceipt(VerifiedBusinessReconciliation original);

    /** Current permission-view digest for this actual viewer; used again before returning cached material. */
    String viewRef(CommandIntentInput.IntentActor viewer);

    /** Current permission to disclose the original target, stable business key, input and result to this viewer. */
    boolean permitsDisclosure(CommandIntentInput.IntentActor viewer, PreparedBusinessOperation original);
}
