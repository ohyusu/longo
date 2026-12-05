package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.List;

/**
 * Fixed first-party persistence boundary for the causal run engine.
 *
 * <p>This is not an extension hook. The engine invokes the methods in one
 * closed order and accepts exactly one committer per run.</p>
 */
public interface CausalCommitter {
    /**
     * Returns the original bounded causal source window selected before this run.
     * An explicitly selected owner-proven projection may require more source facts
     * than fit directly in the final Provider request. The engine still enforces
     * that final request's budget after materialization.
     *
     * @param defaultHistoryLimit ordinary history-tail bound when no source projection was selected
     * @param sourceHistoryLimit absolute source-history bound accepted by the caller
     * @return bounded causal source window
     */
    default List<AgentMessage> loadPrior(int defaultHistoryLimit, int sourceHistoryLimit) {
        return List.of();
    }

    /**
     * Commits newly admitted caller input.
     *
     * @param messages admitted caller messages
     */
    default void commitInput(List<AgentMessage> messages) {}

    /**
     * Commits the complete assistant ToolCall intent and its exact dispatch
     * plan before any handler may start.
     *
     * @param message assistant ToolCall intent
     * @param dispatchPlan runtime-owned dispatch groups in Provider call order
     */
    default void commitToolIntent(AgentMessage message, ToolDispatchPlan dispatchPlan) {}

    /**
     * Commits one settled Tool result in Provider call order. A later serial
     * group cannot dispatch first; handlers in the same Host-attested
     * concurrent group may already have run.
     *
     * @param message settled Tool result
     */
    default void commitToolResult(AgentMessage message) {}

    /**
     * Commits an admitted final assistant message.
     *
     * @param message admitted final message
     */
    default void commitFinal(AgentMessage message) {}

    /**
     * Atomically commits a provisional assistant candidate and the exact
     * runtime-owned feedback that continues the run.
     *
     * @param candidate provisional assistant candidate
     * @param feedback runtime-owned continuation feedback
     */
    default void commitContinuation(AgentMessage candidate, AgentMessage feedback) {}

    /**
     * {@return the process-local no-op committer}
     */
    static CausalCommitter none() {
        return new CausalCommitter() {
        };
    }
}
