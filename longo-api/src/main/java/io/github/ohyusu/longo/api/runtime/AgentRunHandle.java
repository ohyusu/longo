package io.github.ohyusu.longo.api.runtime;

import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Live control and observation surface for one agent run.
 */
public interface AgentRunHandle {
    /**
     * {@return the run identity assigned before execution starts}
     */
    RunId id();

    /**
     * {@return the latest observable live or terminal state}
     */
    AgentRunState state();

    /**
     * {@return an ordered publisher that replays the bounded run history}
     */
    Flow.Publisher<AgentEvent> events();

    /**
     * Queues user input for the next safe turn boundary.
     * Acceptance is process-local and linearized against run completion; it
     * does not mean the model has consumed the input. A later accepted cancellation
     * discards any control input that has not reached a safe boundary.
     *
     * @param message USER message
     * @return acceptance decision
     */
    CompletionStage<ControlResult> steer(AgentMessage message);

    /**
     * Queues user input after the current candidate answer.
     * Acceptance is process-local and linearized against run completion; it
     * does not mean the model has consumed the input. A later accepted cancellation
     * discards any control input that has not reached a safe boundary.
     *
     * @param message USER message
     * @return acceptance decision
     */
    CompletionStage<ControlResult> followUp(AgentMessage message);

    /**
     * Requests cooperative cancellation and discards unconsumed steering and
     * follow-up input. Already-dispatched external work retains its documented
     * outcome and UNKNOWN semantics.
     *
     * @param reason bounded operator-visible reason
     * @return acceptance decision
     */
    CompletionStage<ControlResult> cancel(String reason);

    /**
     * Observes completion without granting the caller authority to finish the run.
     * Completing, cancelling, or timing out a future obtained from this stage affects
     * only that caller's wait. Use {@link #cancel(String)} to request run cancellation.
     *
     * @return a read-only terminal result stage, completed exceptionally when no
     *         authoritative AgentResult is available
     */
    CompletionStage<AgentResult> result();

    /**
     * {@return the terminal result, blocking the caller until completion}
     */
    default AgentResult await() {
        return result().toCompletableFuture().join();
    }
}
