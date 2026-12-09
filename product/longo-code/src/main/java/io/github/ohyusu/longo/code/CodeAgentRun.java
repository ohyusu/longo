package io.github.ohyusu.longo.code;

import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Live control, event and product-outcome surface for one coding task.
 *
 * <p>The generic Runtime remains authoritative for execution and control. This
 * wrapper adds only the terminal coding-product assessment, so an app server or
 * another client boundary does not need to reconstruct product success from
 * Runtime events.</p>
 */
public final class CodeAgentRun {
    private final AgentRunHandle runtime;
    private final CompletionStage<CodeRunOutcome> outcome;

    CodeAgentRun(AgentRunHandle runtime, CompletionStage<CodeRunOutcome> outcome) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.outcome = Objects.requireNonNull(outcome, "outcome").toCompletableFuture().minimalCompletionStage();
    }

    /**
     * @return the Runtime-assigned run identity
     */
    public RunId id() {
        return runtime.id();
    }

    /**
     * @return the latest observable Runtime state
     */
    public AgentRunState state() {
        return runtime.state();
    }

    /**
     * @return ordered, replayable and demand-aware Runtime events
     */
    public Flow.Publisher<AgentEvent> events() {
        return runtime.events();
    }

    /**
     * Queues steering input at the Runtime's next safe boundary.
     *
     * @param message one USER message
     * @return process-local acceptance acknowledgement
     */
    public CompletionStage<ControlResult> steer(AgentMessage message) {
        return runtime.steer(message);
    }

    /**
     * Queues follow-up input after the current candidate answer.
     *
     * @param message one USER message
     * @return process-local acceptance acknowledgement
     */
    public CompletionStage<ControlResult> followUp(AgentMessage message) {
        return runtime.followUp(message);
    }

    /**
     * Requests cooperative cancellation without changing UNKNOWN semantics.
     *
     * @param reason bounded operator-visible reason
     * @return process-local acceptance acknowledgement
     */
    public CompletionStage<ControlResult> cancel(String reason) {
        return runtime.cancel(reason);
    }

    /**
     * Observes the terminal product assessment without granting callers authority to finish the task.
     * Completing, cancelling, or timing out a future obtained from this stage affects only that
     * caller's wait. Use {@link #cancel(String)} to request cooperative Runtime cancellation.
     *
     * @return read-only authoritative terminal coding-product assessment
     */
    public CompletionStage<CodeRunOutcome> outcome() {
        return outcome;
    }

    /**
     * Derives a replacement product outcome while preserving the exact live Runtime handle.
     *
     * @param mapper synchronous Host-side outcome finalizer
     * @return the same Runtime surface with the finalized outcome stage
     */
    public CodeAgentRun mapOutcome(Function<? super CodeRunOutcome, ? extends CodeRunOutcome> mapper) {
        Objects.requireNonNull(mapper, "mapper");
        return new CodeAgentRun(runtime, outcome.thenApply(mapper));
    }

    /**
     * Finalizes both successful and exceptional product assessments on a Host-owned executor.
     * The finalizer may wait for workspace settlement without blocking the Runtime's
     * completion thread. It must preserve exceptional completion when no outcome exists.
     */
    public CodeAgentRun finalizeOutcome(
            BiFunction<? super CodeRunOutcome, Throwable, ? extends CodeRunOutcome> finalizer, Executor executor) {
        Objects.requireNonNull(finalizer, "finalizer");
        Objects.requireNonNull(executor, "executor");
        return new CodeAgentRun(runtime, outcome.handleAsync(finalizer, executor));
    }

    /**
     * @return the terminal coding-product assessment, blocking until ready
     */
    public CodeRunOutcome await() {
        return outcome.toCompletableFuture().join();
    }
}
