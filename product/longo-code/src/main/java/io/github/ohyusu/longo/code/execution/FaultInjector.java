package io.github.ohyusu.longo.code.execution;

import java.io.IOException;

/**
 * Product-private deterministic failure points used by execution recovery tests.
 */
@FunctionalInterface
public interface FaultInjector {
    public FaultInjector NONE = (point, index) -> {};

    public void hit(FaultPoint point, int index) throws IOException;

    /**
     * Failure boundaries whose ordering is part of the execution contract.
     */
    enum FaultPoint {
        COMMAND_AFTER_DISPATCH,
        STDOUT_READ,
        STDERR_READ,
        WORKSPACE_CAPTURE,
        ARTIFACT_WRITE,
        ARTIFACT_BEFORE_FORCE,
        PATCH_JOURNAL_WRITE,
        PATCH_AFTER_DIRECTORY,
        PATCH_AFTER_MOVE,
        PATCH_BEFORE_COMPLETION_FORCE
    }

    /**
     * Simulates loss of the current process without running in-process cleanup.
     */
    final class SimulatedCrash extends Error {
        public SimulatedCrash(String message) {
            super(message);
        }
    }
}
