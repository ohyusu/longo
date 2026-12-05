package io.github.ohyusu.longo.harness.session.input;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionStore;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Harness authority for retained steering and follow-up input occurrences.
 *
 * <p>The Kernel owns only the exact offer/claim/commit boundaries. This store
 * owns Session identity, optimistic user mutations and restart reconciliation;
 * a UI projection is never an input-consumption authority.</p>
 */
public interface SessionInputInbox {
    /**
     * Retains an exact input before the Runtime acknowledges acceptance.
     *
     * @param sessionId owning Session
     * @param targetRunId run that may consume the input
     * @param placement requested causal placement
     * @param message exact USER message occurrence
     */
    void offer(SessionId sessionId, RunId targetRunId, SessionInputPlacement placement, AgentMessage message);

    /**
     * Atomically claims every pending input at one exact run placement.
     *
     * @param sessionId owning Session
     * @param targetRunId consuming run
     * @param placement exact causal placement being claimed
     * @return immutable FIFO messages claimed by this operation
     */
    List<AgentMessage> claim(SessionId sessionId, RunId targetRunId, SessionInputPlacement placement);

    /**
     * Atomically records that distinct, exact claimed messages crossed the Session commit boundary.
     * A repeated identity or invalid claim rejects the whole batch without changing any item.
     *
     * @param sessionId owning Session
     * @param targetRunId run that committed the messages
     * @param messages distinct, exact claimed message occurrences that were committed
     */
    void markConsumed(SessionId sessionId, RunId targetRunId, List<AgentMessage> messages);

    /**
     * Settles unclaimed inputs and isolates claims requiring reconciliation.
     *
     * @param sessionId owning Session
     * @param targetRunId run reaching a terminal boundary
     * @param termination authoritative run termination
     */
    void settleRun(SessionId sessionId, RunId targetRunId, RunTermination termination);

    /**
     * Returns an immutable FIFO snapshot including terminal audit outcomes.
     *
     * @param sessionId owning Session
     * @return immutable retained input items in ordinal order
     */
    List<SessionInputItem> snapshot(SessionId sessionId);

    /**
     * Replaces canonical content while preserving the exact message identity.
     *
     * @param sessionId owning Session
     * @param messageId exact retained message identity
     * @param expectedRevision optimistic current revision
     * @param replacement replacement USER occurrence with the same identity
     * @return authoritative mutation outcome and current item when found
     */
    SessionInputMutationResult replace(SessionId sessionId, MessageId messageId, long expectedRevision,
            AgentMessage replacement);

    /**
     * Discards one input only while its state remains user-editable.
     *
     * @param sessionId owning Session
     * @param messageId exact retained message identity
     * @param expectedRevision optimistic current revision
     * @return authoritative mutation outcome and current item when found
     */
    SessionInputMutationResult discard(SessionId sessionId, MessageId messageId, long expectedRevision);

    /**
     * Promotes one pending follow-up to steering before either placement claims it.
     *
     * @param sessionId owning Session
     * @param messageId exact retained message identity
     * @param expectedRevision optimistic current revision
     * @return authoritative mutation outcome and current item when found
     */
    SessionInputMutationResult promote(SessionId sessionId, MessageId messageId, long expectedRevision);

    /**
     * Reconciles inputs owned by a run that is known to have stopped.
     * Only an append-only Session journal entry matching both the target run
     * and the complete exact message proves consumption.
     *
     * @param sessionId owning Session
     * @param targetRunId stopped run whose claims require reconciliation
     * @param sessionStore authoritative append-only Session journal
     * @return stage yielding the reconciled retained items for the stopped run
     */
    CompletionStage<List<SessionInputItem>> reconcileStoppedRun(SessionId sessionId, RunId targetRunId,
            SessionStore sessionStore);
}
