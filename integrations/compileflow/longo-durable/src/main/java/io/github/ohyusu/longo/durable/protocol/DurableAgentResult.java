package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import java.time.Instant;
import java.util.Objects;

/**
 * Closed result projection preserving Process and Agent terminal distinctions.
 */
public sealed interface DurableAgentResult {
    /**
     * @return the single Agent/Process run identity
     */
    public RunId runId();

    /**
     * A Process-complete run containing a classified Agent result.
     */
    public record Completed(RunId runId, AgentResult result) implements DurableAgentResult {
        /**
         * Validates the shared run identity.
         *
         * @param runId exact run identity
         * @param result classified Agent result
         */
        public Completed {
            runId = Objects.requireNonNull(runId, "runId");
            result = Objects.requireNonNull(result, "result");
            if (!runId.equals(result.runId())) {
                throw new IllegalArgumentException("Result run identity mismatch");
            }
        }
    }

    /**
     * A Process-machine failure before a classified Agent result existed.
     */
    public record ProcessFailed(RunId runId, String errorCode, String errorMessage, Instant completedAt)
            implements DurableAgentResult {
        /**
         * Validates the bounded Process failure projection.
         *
         * @param runId exact run identity
         * @param errorCode stable Process error code
         * @param errorMessage bounded diagnostic
         * @param completedAt terminal instant
         */
        public ProcessFailed {
            runId = Objects.requireNonNull(runId, "runId");
            errorCode = Objects.requireNonNull(errorCode, "errorCode");
            errorMessage = errorMessage == null ? "" : errorMessage;
            completedAt = Objects.requireNonNull(completedAt, "completedAt");
        }
    }

    /**
     * A cooperatively cancelled Process run.
     */
    public record Cancelled(RunId runId, Instant completedAt) implements DurableAgentResult {
        /**
         * Validates the cancellation projection.
         *
         * @param runId exact run identity
         * @param completedAt terminal instant
         */
        public Cancelled {
            runId = Objects.requireNonNull(runId, "runId");
            completedAt = Objects.requireNonNull(completedAt, "completedAt");
        }
    }

    /**
     * A currently active Process run.
     */
    public record NotCompleted(RunId runId, ProcessRunStatus status) implements DurableAgentResult {
        /**
         * Validates that the status is non-terminal.
         *
         * @param runId exact run identity
         * @param status current non-terminal Process status
         */
        public NotCompleted {
            runId = Objects.requireNonNull(runId, "runId");
            status = Objects.requireNonNull(status, "status");
            if (status.isTerminal()) {
                throw new IllegalArgumentException("NotCompleted requires a non-terminal status");
            }
        }
    }

    /**
     * No Process run exists for the supplied identity.
     */
    public record NotFound(RunId runId) implements DurableAgentResult {
        /**
         * Validates the queried identity.
         *
         * @param runId exact queried identity
         */
        public NotFound {
            runId = Objects.requireNonNull(runId, "runId");
        }
    }
}
