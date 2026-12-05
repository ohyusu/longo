package io.github.ohyusu.longo.api.tool;

import java.util.concurrent.CompletionStage;

/**
 * Executable binding of a declared tool. {@link #execute} must return promptly;
 * blocking work belongs on a bounded adapter- or host-owned executor. Runtime
 * cancellation and deadlines cannot preempt work performed before the stage
 * is returned. Cancellation of the returned stage is only a best-effort
 * notification and is not proof that invocation-owned or external work has
 * quiesced.
 */
@FunctionalInterface
public interface ToolHandler {
    /**
     * Executes an already validated and policy-authorized invocation. Handlers
     * remain responsible for honoring the cooperative cancellation token and
     * deadline, and for owning the lifecycle of any work they start. Work that
     * cannot be cooperatively quiesced belongs behind an isolated, externally
     * reconcilable execution boundary.
     *
     * @param invocation exact invocation and correlation identities
     * @param context deadline and cooperative cancellation
     * @return a non-null stage yielding the authoritative tool result
     */
    CompletionStage<ToolResult> execute(ToolInvocation invocation, ToolExecutionContext context);
}
