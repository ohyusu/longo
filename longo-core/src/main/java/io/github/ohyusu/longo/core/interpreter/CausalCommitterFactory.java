package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;

/**
 * First-party factory opening one fixed causal committer for one run.
 */
@FunctionalInterface
public interface CausalCommitterFactory {
    /**
     * Opens the single committer owned by one run.
     *
     * @param runId run identity
     * @param deadline absolute run deadline
     * @param cancellationToken run cancellation signal
     * @return causal committer for the run
     */
    CausalCommitter open(RunId runId, Instant deadline, CancellationToken cancellationToken);

    /**
     * {@return a factory that opens process-local no-op committers}
     */
    static CausalCommitterFactory none() {
        return (runId, deadline, cancellationToken) -> CausalCommitter.none();
    }
}
