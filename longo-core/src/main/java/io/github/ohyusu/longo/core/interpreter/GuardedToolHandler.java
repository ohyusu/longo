package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolHandler;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;

/**
 * Keeps a synchronous admission check inside the runner's Tool dispatch boundary.
 * @hidden
 */
public final class GuardedToolHandler implements ToolHandler {
    private final ToolHandler delegate;
    private final BiFunction<ToolInvocation, ToolExecutionContext, AdmissionDecision> admission;

    /**
     * Binds a source check to the exact handler it protects.
     * @param delegate original handler
     * @param admission synchronous check for this invocation
     */
    public GuardedToolHandler(ToolHandler delegate,
            BiFunction<ToolInvocation, ToolExecutionContext, AdmissionDecision> admission) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.admission = Objects.requireNonNull(admission, "admission");
    }

    @Override
    public CompletionStage<ToolResult> execute(ToolInvocation invocation, ToolExecutionContext context) {
        // Direct invocations outside a runner have no injected clock.
        return dispatch(this, invocation, context, Clock.systemUTC());
    }

    static CompletionStage<ToolResult> dispatch(ToolHandler handler, ToolInvocation invocation,
            ToolExecutionContext context, Clock clock) {
        // Both executor admission and source admission may block. Recheck at each
        // entry, never after a handler has produced an authoritative result.
        while (true) {
            // The injected clock may block while the waiter retires this invocation.
            var now = clock.instant();
            if (context.cancellationToken().isCancellationRequested()) {
                return CompletableFuture.completedFuture(ToolResult.failure("TOOL_CANCELLED",
                        "Tool was not executed because the run was cancelled"));
            }
            if (!now.isBefore(context.deadline())) {
                return CompletableFuture.completedFuture(ToolResult.terminalFailure("TOOL_TIMEOUT_BEFORE_DISPATCH",
                        "Tool deadline elapsed before dispatch"));
            }
            if (!(handler instanceof GuardedToolHandler guarded)) {
                return handler.execute(invocation, context);
            }
            AdmissionDecision decision = guarded.admission.apply(invocation, context);
            if (decision.outcome() == AdmissionDecision.Outcome.REJECT) {
                return CompletableFuture.completedFuture(
                        ToolResult.terminalFailure(decision.reasonCode(), decision.explanation()));
            }
            handler = guarded.delegate;
        }
    }
}
