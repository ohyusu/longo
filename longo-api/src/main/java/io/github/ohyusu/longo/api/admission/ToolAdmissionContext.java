package io.github.ohyusu.longo.api.admission;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.tool.ToolCall;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Exact immutable facts at the validated pre-dispatch Tool boundary.
 *
 * @param runId exact run identity
 * @param turnId exact provider-turn identity
 * @param agent immutable Agent definition
 * @param call validated Tool call
 * @param tool exact name-bound executable Tool
 * @param requestMetadata immutable request metadata
 * @param deadline absolute run deadline
 * @param cancellationToken cooperative cancellation signal
 */
public record ToolAdmissionContext(RunId runId, TurnId turnId, Agent agent, ToolCall call, Tool tool,
        Map<String, String> requestMetadata, Instant deadline, CancellationToken cancellationToken) {
    /**
     * Validates an exact name-bound Tool invocation context.
     *
     * @param runId exact run identity
     * @param turnId exact provider-turn identity
     * @param agent immutable Agent definition
     * @param call validated Tool call
     * @param tool exact name-bound executable Tool
     * @param requestMetadata immutable request metadata
     * @param deadline absolute run deadline
     * @param cancellationToken cooperative cancellation signal
     */
    public ToolAdmissionContext {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        agent = Objects.requireNonNull(agent, "agent");
        call = Objects.requireNonNull(call, "call");
        tool = Objects.requireNonNull(tool, "tool");
        if (!call.toolName().equals(tool.spec().name())) {
            throw new IllegalArgumentException("call and Tool names must match exactly");
        }
        requestMetadata = ApiValues.immutableStringMap(requestMetadata, "requestMetadata");
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(cancellationToken, "cancellationToken");
    }

    @Override
    public String toString() {
        return "ToolAdmissionContext[runId=" + runId + ", turnId=" + turnId + ", agentId=" + agent.id() + ", callId="
                + call.id() + ", toolName=" + tool.spec().name() + ", argumentBytes="
                + call.input().raw().getBytes(StandardCharsets.UTF_8).length
                + ", requestMetadataEntries=" + requestMetadata.size() + ", deadline=" + deadline + ']';
    }
}
