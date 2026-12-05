package io.github.ohyusu.longo.process;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.util.Objects;
import java.util.concurrent.ExecutionException;

/**
 * A narrow, thread-safe CompileFlow component that invokes a host-owned Agent
 * runner. It does not own or close the runner.
 */
public final class ProcessAgentAction {
    private final AgentRunner runner;
    private final Agent agent;

    /**
     * Creates a process action for one immutable Agent definition.
     *
     * @param runner host-owned runner
     * @param agent immutable Agent definition
     */
    public ProcessAgentAction(AgentRunner runner, Agent agent) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.agent = Objects.requireNonNull(agent, "agent");
    }

    /**
     * Executes an exact Agent request and returns its classified result.
     * Interrupting the process action cooperatively aborts the Agent run.
     *
     * @param request Agent input
     * @return terminal Agent result, including non-success terminations
     */
    public AgentResult execute(AgentRequest request) {
        AgentRunHandle handle = runner.start(agent, Objects.requireNonNull(request, "request"));
        try {
            return handle.result().toCompletableFuture().get();
        } catch (InterruptedException interrupted) {
            try {
                handle.cancel("CompileFlow process action was interrupted");
            } catch (RuntimeException | Error cancellationFailure) {
                interrupted.addSuppressed(cancellationFailure);
            } finally {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("Longo action was interrupted", interrupted);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Longo action failed", cause);
        }
    }

    /**
     * Convenience process method for the common String-in/String-out node.
     * Non-success Agent terminations fail the enclosing process rather than
     * returning partial or ambiguous text.
     *
     * @param prompt user prompt
     * @return committed Agent text
     */
    public String executeText(String prompt) {
        AgentResult result = execute(AgentRequest.text(prompt));
        if (result.termination() != RunTermination.COMPLETED) {
            throw new IllegalStateException(
                    "Agent run " + result.runId() + " ended with " + result.termination() + " ("
                    + result.terminalFailure().map(failure -> failure.reasonCode()).orElse("unspecified") + ")");
        }
        return result.text();
    }
}
