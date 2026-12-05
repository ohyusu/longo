package io.github.ohyusu.longo.api.tool;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Map;
import java.util.Objects;

/**
 * Concrete invocation delivered to a bound tool handler.
 *
 * @param runId owning run identity
 * @param turnId provider turn that proposed the call
 * @param callId provider tool-call identity
 * @param toolName resolved configured tool name
 * @param input lossless validated input matching the frozen Tool contract
 * @param context bounded host execution context
 */
public record ToolInvocation(RunId runId, TurnId turnId, ToolCallId callId, String toolName, ToolInput input,
        Map<String, String> context) {
    /**
     * Snapshots the authorized invocation delivered to exactly one handler.
     *
     * @param runId owning run identity
     * @param turnId provider turn that proposed the call
     * @param callId provider tool-call identity
     * @param toolName resolved configured tool name
     * @param input lossless validated input matching the frozen Tool contract
     * @param context bounded host execution context
     */
    public ToolInvocation {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        callId = Objects.requireNonNull(callId, "callId");
        toolName = ApiValues.requireText(toolName, "toolName", 128);
        input = Objects.requireNonNull(input, "input");
        context = ApiValues.immutableStringMap(context, "context");
    }

    @Override
    public String toString() {
        return "ToolInvocation[runId=" + runId + ", turnId=" + turnId + ", callId=" + callId + ", toolName=" + toolName
                + ", inputKind=" + input.getClass().getSimpleName() + ", inputBytes="
                + input.raw().getBytes(StandardCharsets.UTF_8).length + ", contextEntries="
                + context.size() + ']';
    }
}
