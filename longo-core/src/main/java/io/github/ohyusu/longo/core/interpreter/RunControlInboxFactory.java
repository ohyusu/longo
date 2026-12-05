package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.identity.RunId;

/**
 * Opens one exact run-scoped control mechanism for the reference interpreter.
 */
@FunctionalInterface
public interface RunControlInboxFactory {
    /**
     * Opens the control mechanism owned by the selected Run.
     *
     * @param runId run identity
     * @return a non-null inbox bound to the exact run identity
     */
    RunControlInbox open(RunId runId);

    /**
     * {@return a factory creating independent process-local FIFO inboxes}
     */
    static RunControlInboxFactory inMemory() {
        return ignored -> RunControlInbox.inMemory();
    }
}
