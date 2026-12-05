package io.github.ohyusu.longo.producthost.context;

import java.util.ArrayList;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RunOutcomeGuidanceProjectorTest {
    private final RunOutcomeGuidanceProjector projector = new RunOutcomeGuidanceProjector();

    @Test
    void injectsOneEphemeralReminderImmediatelyAfterSuccessfulPatch() {
        List<AgentMessage> messages = exchange("apply_patch", ToolResult.success("changed"));

        List<AgentMessage> effective = transform(messages);

        assertThat(effective).hasSize(messages.size() + 1);
        assertThat(effective.subList(0, messages.size())).containsExactlyElementsOf(messages);
        assertThat(effective.get(messages.size())).satisfies(message -> {
            assertThat(message.role()).isEqualTo(MessageRole.CONTEXT);
            assertThat(message.requireTextOnly())
                .contains("compare the resulting diff with every explicit requirement")
                .contains("at the named event before a later read")
                .contains("compilation alone is insufficient for behavioral requirements")
                .contains("focused automated assertions")
                .contains("run the smallest decisive validation once")
                .contains("Do not repeat an equivalent successful test command");
            assertThat(message.metadata())
                .containsEntry("context.kind", "run-outcome-guidance")
                .containsEntry("context.tool-call", "call");
        });
    }

    @Test
    void injectsTheSameAcceptanceReminderAfterSuccessfulWriteFile() {
        List<AgentMessage> messages = exchange("write_file", ToolResult.success("changed"));

        List<AgentMessage> effective = transform(messages);

        assertThat(effective).hasSize(messages.size() + 1);
        assertThat(effective.get(messages.size()).metadata())
            .containsEntry("context.kind", "run-outcome-guidance")
            .containsEntry("context.tool-call", "call");
    }

    @Test
    void ignoresFailedPatchesAndOtherSuccessfulTools() {
        assertThat(transform(exchange("apply_patch", ToolResult.failure("patch.failed", "failed"))))
            .containsExactlyElementsOf(exchange("apply_patch", ToolResult.failure("patch.failed", "failed")));
        assertThat(transform(exchange("read_file", ToolResult.success("read"))))
            .containsExactlyElementsOf(exchange("read_file", ToolResult.success("read")));
    }

    @Test
    void keepsMutationFactsThroughValidationAndConstrainsTheFinalSummary() {
        List<AgentMessage> messages = new ArrayList<>(exchange("edit_file", ToolResult.success("changed")));
        ToolCallId validationId = ToolCallId.of("validation");
        messages.add(AgentMessage.assistant(MessageId.of("validate"), "",
                List.of(new ToolCall(validationId, "run_command", "{}"))));
        messages.add(AgentMessage.tool(MessageId.of("validated"), validationId, "14 tests passed",
                ToolResultFact.from("run_command", ToolResult.success("14 tests passed")), Map.of()));

        List<AgentMessage> effective = transform(messages);

        assertThat(effective).hasSize(messages.size() + 1);
        assertThat(effective.get(messages.size()).requireTextOnly())
            .contains("this run changed the workspace")
            .contains("Lead with the implemented or fixed outcome")
            .contains("Do not claim that no command or modification was needed")
            .contains("never mention Host context, environment snapshots");
    }

    @Test
    void constrainsAReadOnlySuccessfulCommandSummary() {
        List<AgentMessage> messages = exchange("run_command", ToolResult.success("14 tests passed"));

        List<AgentMessage> effective = transform(messages);

        assertThat(effective).hasSize(messages.size() + 1);
        assertThat(effective.get(messages.size()).requireTextOnly())
            .contains("this run did execute `run_command`")
            .contains("command succeeded")
            .contains("State what was checked and the concrete result")
            .contains("Do not claim that no command or action was needed");
    }

    @Test
    void preservesTheLatestCommandFailureAsAVisibleFinalFact() {
        List<AgentMessage> messages = exchange("run_command", ToolResult.failure("command.failed", "1 test failed"));

        List<AgentMessage> effective = transform(messages);

        assertThat(effective).hasSize(messages.size() + 1);
        assertThat(effective.get(messages.size()).requireTextOnly())
            .contains("latest result was not a success")
            .contains("Acknowledge that exact failure or uncertainty");
    }

    @Test
    void aSuccessfulExplorationCommandIsNotAReasonToEndTheTask() {
        List<AgentMessage> messages = exchange("run_command", ToolResult.success("README.md\npom.xml"));

        String guidance = transform(messages).get(messages.size()).requireTextOnly();

        assertThat(guidance).doesNotContain("Verification summary boundary", "Produce the final answer");
        assertThat(guidance).contains("command succeeded", "does not establish");
    }

    @Test
    void aSuccessfulDiffAfterAnEditCannotBePresentedAsSuccessfulValidation() {
        List<AgentMessage> messages = new ArrayList<>(exchange("edit_file", ToolResult.success("changed")));
        ToolCallId id = ToolCallId.of("diff");
        messages.add(AgentMessage.assistant(MessageId.of("diff-call"), "",
                List.of(new ToolCall(id, "run_command", "{\"argv\":[\"git\",\"diff\",\"--stat\"]}"))));
        messages.add(AgentMessage.tool(MessageId.of("diff-result"), id, "Main.java | 2 +-",
                ToolResultFact.from("run_command", ToolResult.success("Main.java | 2 +-")), Map.of()));

        String guidance = transform(messages).get(messages.size()).requireTextOnly();

        assertThat(guidance).doesNotContain("completed a successful validation", "Produce the final answer now");
        assertThat(guidance).contains("workspace", "does not establish");
    }

    @Test
    void aFailedCommandAfterAnEditIsNotOverwrittenByTheEarlierMutationReminder() {
        List<AgentMessage> messages = new ArrayList<>(exchange("edit_file", ToolResult.success("changed")));
        ToolCallId id = ToolCallId.of("failed-check");
        messages.add(AgentMessage.assistant(MessageId.of("check-call"), "",
                List.of(new ToolCall(id, "run_command", "{}"))));
        messages.add(AgentMessage.tool(MessageId.of("check-result"), id, "1 test failed",
                ToolResultFact.from("run_command", ToolResult.failure("command.failed", "1 test failed")), Map.of()));

        AgentMessage guidance = transform(messages).get(messages.size());

        assertThat(guidance.requireTextOnly()).contains("latest result was not a success");
        assertThat(guidance.metadata()).containsEntry("context.tool-call", "failed-check");
    }

    @Test
    void aLaterMutationReminderIsAnchoredToTheEditNotAnOlderCommand() {
        List<AgentMessage> messages = new ArrayList<>(exchange("run_command", ToolResult.success("checked")));
        ToolCallId id = ToolCallId.of("later-edit");
        messages.add(AgentMessage.assistant(MessageId.of("edit-call"), "", List.of(new ToolCall(id, "edit_file", "{}"))));
        messages.add(AgentMessage.tool(MessageId.of("edit-result"), id, "changed",
                ToolResultFact.from("edit_file", ToolResult.success("changed")), Map.of()));

        AgentMessage guidance = transform(messages).get(messages.size());

        assertThat(guidance.requireTextOnly()).contains("Post-mutation acceptance check");
        assertThat(guidance.metadata()).containsEntry("context.tool-call", "later-edit");
    }

    @Test
    void doesNotCarryAPreviousRunMutationAcrossTheLatestUserBoundary() {
        List<AgentMessage> messages = new ArrayList<>(exchange("edit_file", ToolResult.success("changed")));
        messages.add(AgentMessage.user(MessageId.of("next-user"), "explain this code"));
        messages.add(AgentMessage.assistant(MessageId.of("next-answer"), "answer", List.of()));

        assertThat(transform(messages)).containsExactlyElementsOf(messages);
    }

    private List<AgentMessage> transform(List<AgentMessage> messages) {
        return projector
            .project(messages,
                    HarnessStepContext
                        .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant
                            .now()
                            .plusSeconds(30))
                        .build())
            .toCompletableFuture()
            .join();
    }

    private static List<AgentMessage> exchange(String toolName, ToolResult result) {
        ToolCallId callId = ToolCallId.of("call");
        ToolCall call = new ToolCall(callId, toolName, "{}");
        return List.of(AgentMessage.system(MessageId.of("system"), "system"),
                AgentMessage.user(MessageId.of("user"), "change the code"),
                AgentMessage.assistant(MessageId.of("assistant"), "", List.of(call)),
                AgentMessage.tool(MessageId.of("tool"), callId, result.requireTextOnly(),
                        ToolResultFact.from(toolName, result), Map.of()));
    }
}
