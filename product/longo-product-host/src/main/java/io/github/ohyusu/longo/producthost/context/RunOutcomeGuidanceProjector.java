package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Keeps current-run mutation, command and final-answer facts causally aligned.
 */
public final class RunOutcomeGuidanceProjector implements ContextProjector {
    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("run-outcome-guidance", "2");
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        int boundary = latestUserBoundary(messages);
        ObservedCall mutation = latestSuccessfulMutation(messages, boundary);
        ObservedCall command = latestCommand(messages, boundary);
        if (mutation == null && command == null) {
            return CompletableFuture.completedFuture(messages);
        }
        boolean mutationIsLatest =
                mutation != null && (command == null || mutation.resultIndex() > command.resultIndex());

        String instruction = mutation != null && command != null && command.resultIndex() > mutation.resultIndex()
                && command.outcome() == ToolResult.Outcome.SUCCEEDED
                ? "Run activity: this run changed the workspace and a later command succeeded. Command success "
                + "alone does not establish verification coverage or task completion. Continue any remaining "
                + "required work using the actual command results and current verification evidence. When ready, "
                + "summarize the task. Lead with the implemented or fixed outcome, then name the decisive check "
                + "and result or the remaining validation limitation briefly. Do not claim that "
                + "no command or modification was needed, and never mention Host context, environment snapshots, "
                + "recovery mechanics, evidence fields, or bookkeeping."
                : mutationIsLatest
                ? "Post-mutation acceptance check: before validation, compare the resulting diff with "
                + "every explicit requirement. For a diagnostic about a location or state, confirm the code captures "
                + "it at the named event before a later read, write, or transition advances it. Correct the patch now "
                + "if it does not. Validation scope must match requirement scope: compilation alone is insufficient "
                + "for behavioral requirements, which need focused automated assertions of the literal behavior. "
                + "After the final mutation, run the smallest decisive validation once. Do not repeat an equivalent "
                + "successful test command under alternate wrappers unless the workspace changed or the prior check "
                + "did not cover an explicit requirement."
                : command.outcome() == ToolResult.Outcome.SUCCEEDED
                ? "Command-result boundary: this run did execute `run_command`, and the command succeeded. "
                + "This alone does not establish verification coverage or task completion; continue any required "
                + "exploration, implementation or validation. When summarizing, use those exact results. "
                + "State what was checked and the concrete "
                + "result briefly. Do not claim that no command or action was needed, and do not mention Host context, "
                + "environment snapshots, recovery mechanics, evidence fields, or bookkeeping."
                : "Command-result boundary: this run did attempt `run_command`, and its latest result was not a "
                + "success. Acknowledge that exact failure or uncertainty in the final answer unless a materially "
                + "different action can resolve it. Do not claim that no command or action occurred.";
        ObservedCall anchor = mutationIsLatest ? mutation : command;
        List<AgentMessage> effective = new ArrayList<>(messages.size() + 1);
        effective.addAll(messages);
        effective.add(AgentMessage.context(ContextMessageIdentity.derived("run-outcome", context.turnId().value()), instruction,
                Map.of("context.kind", "run-outcome-guidance", "context.tool-call", anchor.call().id().value())));
        return CompletableFuture.completedFuture(List.copyOf(effective));
    }

    private static ObservedCall latestSuccessfulMutation(List<AgentMessage> messages, int boundary) {
        for (int resultIndex = messages.size() - 1; resultIndex > boundary; resultIndex--) {
            ObservedCall call = observedCall(messages, boundary, resultIndex);
            if (call != null && call.outcome() == ToolResult.Outcome.SUCCEEDED
                    && isWorkspaceWrite(call.call().toolName())) {
                return call;
            }
        }
        return null;
    }

    private static ObservedCall latestCommand(List<AgentMessage> messages, int boundary) {
        for (int resultIndex = messages.size() - 1; resultIndex > boundary; resultIndex--) {
            ObservedCall call = observedCall(messages, boundary, resultIndex);
            if (call != null && call.call().toolName().equals("run_command")) {
                return call;
            }
        }
        return null;
    }

    private static ObservedCall observedCall(List<AgentMessage> messages, int boundary, int resultIndex) {
        AgentMessage result = messages.get(resultIndex);
        if (result.role() != MessageRole.TOOL || result.toolResult().isEmpty() || result.inResponseTo().isEmpty()) {
            return null;
        }
        for (int assistantIndex = resultIndex - 1; assistantIndex > boundary; assistantIndex--) {
            AgentMessage assistant = messages.get(assistantIndex);
            if (assistant.role() != MessageRole.ASSISTANT) {
                continue;
            }
            for (ToolCall call : assistant.toolCalls()) {
                if (call.id().equals(result.inResponseTo().orElseThrow())) {
                    return new ObservedCall(call, result.toolResult().orElseThrow().outcome(), resultIndex);
                }
            }
        }
        return null;
    }

    private static int latestUserBoundary(List<AgentMessage> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index).role() == MessageRole.USER) {
                return index;
            }
        }
        return -1;
    }

    private static boolean isWorkspaceWrite(String toolName) {
        return toolName.equals("edit_file") || toolName.equals("write_file") || toolName.equals("apply_patch");
    }

    private record ObservedCall(ToolCall call, ToolResult.Outcome outcome, int resultIndex) {}
}
