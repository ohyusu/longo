package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;

/**
 * Lifecycle of the concrete optional Durable Product runner, not a Kernel extension.
 */
public interface ProductRetainedExecution {
    /**
     * Called only after Product terminal evidence has been published.
     */
    void published(CodeRunOutcome outcome);

    /**
     * Detaches this transport. The Host remains the owner of execution resources.
     */
    void detached();
}
