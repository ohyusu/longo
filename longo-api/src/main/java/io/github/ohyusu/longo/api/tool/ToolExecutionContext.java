package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Deadline, cooperative cancellation, and observational progress delivered to
 * a tool handler.
 *
 * <p>Logical value equality retains the original deadline and cancellation-token
 * components. The optional observer does not participate in equality, hashing,
 * or the text representation. This is a class rather than a record so that the
 * observer remains an execution capability, not an exposed data component.</p>
 */
public final class ToolExecutionContext {
    private static final Consumer<ToolProgress> NO_PROGRESS = ignored -> {};
    private final Instant deadline;
    private final CancellationToken cancellationToken;
    private final Consumer<ToolProgress> progressConsumer;

    /**
     * Creates a Tool context whose disposable progress reports are ignored.
     *
     * @param deadline absolute runtime deadline the handler must respect
     * @param cancellationToken cooperative cancellation signal
     */
    public ToolExecutionContext(Instant deadline, CancellationToken cancellationToken) {
        this(deadline, cancellationToken, NO_PROGRESS);
    }

    /**
     * Creates a Tool context with an explicit observer for disposable progress reports.
     *
     * @param deadline absolute runtime deadline the handler must respect
     * @param cancellationToken cooperative cancellation signal
     * @param progressConsumer host observer for disposable progress snapshots
     */
    public ToolExecutionContext(Instant deadline, CancellationToken cancellationToken,
            Consumer<ToolProgress> progressConsumer) {
        this.deadline = Objects.requireNonNull(deadline, "deadline");
        this.cancellationToken = Objects.requireNonNull(cancellationToken, "cancellationToken");
        this.progressConsumer = Objects.requireNonNull(progressConsumer, "progressConsumer");
    }

    /**
     * Returns the absolute runtime deadline supplied to the handler.
     *
     * @return Tool execution deadline
     */
    public Instant deadline() {
        return deadline;
    }

    /**
     * Returns the cooperative cancellation signal supplied to the handler.
     *
     * @return Tool cancellation token
     */
    public CancellationToken cancellationToken() {
        return cancellationToken;
    }

    @Override
    public final boolean equals(Object other) {
        return this == other
                || other instanceof ToolExecutionContext context && deadline.equals(context.deadline)
                && cancellationToken.equals(context.cancellationToken);
    }

    @Override
    public final int hashCode() {
        return 31 * deadline.hashCode() + cancellationToken.hashCode();
    }

    @Override
    public final String toString() {
        return "ToolExecutionContext[deadline=" + deadline + ", cancellationToken=" + cancellationToken + "]";
    }

    /**
     * Reports a replaceable observation. Observer failure is deliberately
     * isolated from Tool execution and can never change the Tool outcome.
     *
     * @param progress current progress snapshot
     */
    public void reportProgress(ToolProgress progress) {
        Objects.requireNonNull(progress, "progress");
        try {
            progressConsumer.accept(progress);
        } catch (RuntimeException ignored) {
            // An optional observer must not affect execution or settlement.
        }
    }
}
