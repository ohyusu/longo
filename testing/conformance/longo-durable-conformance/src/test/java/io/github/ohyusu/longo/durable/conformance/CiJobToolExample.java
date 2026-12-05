package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Reference binding for "run CI and return its final outcome".
 * Submission acceptance is not this Tool's completion contract.
 */
final class CiJobToolExample {
    private CiJobToolExample() {
    }

    static DurableToolBinding bind(ResolvedTool tool, String implementationDigest, EffectRecoveryPlan recovery,
            CiService ci, Function<ProcessRunId, Optional<ProcessRun>> originalRuns) {
        Objects.requireNonNull(ci, "ci");
        Objects.requireNonNull(originalRuns, "originalRuns");
        return DurableToolBinding.reconcile(tool, implementationDigest, recovery,
                (invocation, attempt) -> result(ci.submit(operation(invocation, attempt), attempt.deadline())),
                (invocation, attempt) -> {
                    Operation operation = operation(invocation, attempt);
                    Observation observation = null;
                    RuntimeException inspectionFailure = null;
                    try {
                        observation = ci.inspect(operation, attempt.deadline());
                    } catch (RuntimeException unavailable) {
                        inspectionFailure = unavailable;
                    }
                    if (observation == null || !observation.terminal()) {
                        // Read the original CF stop intent; never invent a second cancellation flag.
                        ProcessRun run = originalRuns.apply(new ProcessRunId(invocation.runId().value()))
                                .orElseThrow(() -> new IllegalStateException("Original Run is unavailable"));
                        if (run.termination() != null) {
                            // Cancellation concerns this existing operation. It cannot submit another job.
                            observation = ci.cancel(operation, run.termination().intentId(), attempt.deadline());
                        }
                    }
                    if (observation != null && observation.terminal()) {
                        return EffectReconcileOutcome.confirmed(result(observation));
                    }
                    if (inspectionFailure != null) {
                        // Until cancellation or another result is confirmed, retain the original UNKNOWN diagnostic.
                        throw inspectionFailure;
                    }
                    return EffectReconcileOutcome.unknown();
                });
    }

    private static Operation operation(ToolInvocation invocation, DurableEffectContext attempt) {
        return new Operation(attempt.idempotencyKey(), invocation.input().raw());
    }

    private static ToolResult result(Observation observation) {
        return switch (observation.state()) {
            case SUCCEEDED -> ToolResult.success(observation.detail());
            case FAILED -> ToolResult.terminalFailure("ci.failed", observation.detail());
            case CANCELLED -> ToolResult.terminalFailure("ci.cancelled", observation.detail());
            case RUNNING, UNKNOWN -> ToolResult.unknown("ci.result.pending",
                    "The final outcome of the original CI operation is not confirmed");
        };
    }

    /**
     * Business-specific client contract. Implementations must bound every I/O by the supplied deadline,
     * bind every response to the exact operation and input, and retain terminal facts across restarts.
     * A missing lookup is UNKNOWN, not proof of non-execution. Cancel is idempotent by stopIntentId.
     */
    interface CiService {
        Observation submit(Operation operation, Instant deadline);

        Observation inspect(Operation operation, Instant deadline);

        Observation cancel(Operation operation, UUID stopIntentId, Instant deadline);
    }

    /** The stable CF Effect identity is also the provider's client-supplied operation key. */
    record Operation(String id, String input) {
        Operation {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(input, "input");
        }
    }

    enum State {
        RUNNING, SUCCEEDED, FAILED, CANCELLED, UNKNOWN
    }

    record Observation(State state, String detail) {
        Observation {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(detail, "detail");
        }

        boolean terminal() {
            return state == State.SUCCEEDED || state == State.FAILED || state == State.CANCELLED;
        }
    }
}
