package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ToolLoopGuidanceProjectorTest {
    private final ToolLoopGuidanceProjector guard = new ToolLoopGuidanceProjector();

    @Test
    void injectsEphemeralGuidanceForEquivalentCallsAndResults() {
        List<AgentMessage> messages = transcript(List.of(new Round("""
                        {"path":"Main.java","startLine":1}""",
                        "{\"content\":\"same\",\"path\":\"Main.java\"}"),
                new Round("{\"startLine\":1,\"path\":\"Main.java\"}", """
                        {"path":"Main.java","content":"same"}"""),
                new Round("{\"path\":\"Main.java\",\"startLine\":1}", """
                        {"content":"same","path":"Main.java"}""")));

        List<AgentMessage> effective = transform(messages, 4);

        assertThat(effective).hasSize(messages.size() + 1);
        assertThat(effective.subList(0, messages.size())).containsExactlyElementsOf(messages);
        assertThat(effective.get(effective.size() - 1)).satisfies(message -> {
            assertThat(message.role()).isEqualTo(MessageRole.CONTEXT);
            assertThat(message.requireTextOnly())
                .contains("last 3 model turns")
                .contains("read_file")
                .contains("Do not issue it again unchanged");
            assertThat(message.metadata())
                .containsEntry("context.kind", "tool-loop-guidance")
                .containsEntry("context." + "streak", "3");
        });
    }

    @Test
    void doesNotTreatAChangedResultAsNoProgress() {
        List<AgentMessage> messages = transcript(List.of(new Round("{\"path\":\"Main.java\"}", "{\"value\":1}"),
                new Round("{\"path\":\"Main.java\"}", "{\"value\":2}"),
                new Round("{\"path\":\"Main.java\"}", "{\"value\":2}")));

        assertThat(transform(messages, 4)).containsExactlyElementsOf(messages);
    }

    @Test
    void escalatesOnlyAfterFiveIdenticalKnownOutcomes() {
        Round repeated = new Round("{\"query\":\"needle\"}", "{\"matches\":[]}");
        List<AgentMessage> four = transcript(List.of(repeated, repeated, repeated, repeated));
        List<AgentMessage> five = transcript(List.of(repeated, repeated, repeated, repeated, repeated));

        assertThat(transform(four, 5).get(four.size()).requireTextOnly()).doesNotContain("Stop this loop");
        assertThat(transform(five, 6).get(five.size()).requireTextOnly())
            .contains("Stop this loop")
            .contains("last 5 model turns");
    }

    @Test
    void intervenesAfterTheSecondIdenticalKnownPatchFailure() {
        List<AgentMessage> once = failedPatchTranscript(1);
        List<AgentMessage> twice = failedPatchTranscript(2);
        List<AgentMessage> threeTimes = failedPatchTranscript(3);

        assertThat(transform(once, 2)).containsExactlyElementsOf(once);
        assertThat(transform(twice, 3).get(twice.size()).requireTextOnly())
            .contains("last 2 model turns")
            .contains("apply_patch")
            .contains("Do not issue it again unchanged");
        assertThat(transform(threeTimes, 4).get(threeTimes.size()).requireTextOnly()).contains("Stop this loop");
    }

    @Test
    void groupsMalformedAndWrappedPatchArgumentsAsOneRecoverableRootCause() {
        List<AgentMessage> messages = invalidPatchArgumentsTranscript();

        ToolLoopGuidanceProjector jsonGuard = new ToolLoopGuidanceProjector(
                List.of(jsonTool("apply_patch"), jsonTool("write_file")));
        assertThat(transform(jsonGuard, messages, 3).get(messages.size()).requireTextOnly())
            .contains("last 2 `apply_patch` calls failed the same input contract")
            .contains("Do not wrap the tool input in an `arguments` field")
            .contains("switch to `write_file`")
            .contains("`path`, `expectedSha256`, and `content`");
    }

    @Test
    void missingToolBindingsDoNotInventAReplacementEditor() {
        List<AgentMessage> messages = invalidPatchArgumentsTranscript();

        assertThat(transform(messages, 3).get(messages.size()).requireTextOnly())
            .doesNotContain("write_file")
            .contains("declared input contract");
    }

    @Test
    void replacementFallbackRequiresAnAvailableJsonWriteFileContract() {
        List<AgentMessage> messages = invalidPatchArgumentsTranscript();
        ToolSpec freeformWrite = ToolSpec.builder("write_file")
            .description("A free-form tool is not the JSON workspace writer")
            .inputContract(ToolInputContract.grammar(ToolInputContract.GrammarSyntax.LARK, "start: /.+/"))
            .build();
        for (List<ToolSpec> tools : List.of(List.of(jsonTool("apply_patch")),
                List.of(jsonTool("apply_patch"), freeformWrite))) {
            ToolLoopGuidanceProjector projector = new ToolLoopGuidanceProjector(tools);
            assertThat(transform(projector, messages, 3).get(messages.size()).requireTextOnly())
                .doesNotContain("write_file")
                .contains("declared input contract");
        }
    }

    private static ToolSpec jsonTool(String name) {
        return ToolSpec.builder(name).description("Workspace JSON contract fixture")
            .inputSchema("{\"type\":\"object\"}").build();
    }

    private List<AgentMessage> transform(List<AgentMessage> messages, int turn) {
        return transform(guard, messages, turn);
    }

    private List<AgentMessage> transform(ToolLoopGuidanceProjector projector, List<AgentMessage> messages, int turn) {
        return projector
            .project(messages,
                    HarnessStepContext
                        .builder(AgentId.of("test-agent"), RunId.of("guard-run"), TurnId.of("guard-turn-" + turn),
                                Instant.now().plusSeconds(30))
                        .build())
            .toCompletableFuture()
            .join();
    }

    private static List<AgentMessage> transcript(List<Round> rounds) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system instructions"));
        messages.add(AgentMessage.user(MessageId.of("user"), "inspect the workspace"));
        for (int index = 0; index < rounds.size(); index++) {
            Round round = rounds.get(index);
            ToolCallId callId = ToolCallId.of("call-" + index);
            messages.add(AgentMessage.assistant(MessageId.of("assistant-" + index), "",
                    List.of(new ToolCall(callId, "read_file", round.arguments()))));
            messages.add(AgentMessage.toolStructured(MessageId.of("tool-" + index), callId, "same result",
                    round.result(), ToolResultFact.from("read_file", ToolResult.success("same result")), Map.of()));
        }
        return List.copyOf(messages);
    }

    private static List<AgentMessage> failedPatchTranscript(int rounds) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system instructions"));
        messages.add(AgentMessage.user(MessageId.of("user"), "change Main.java"));
        for (int index = 0; index < rounds; index++) {
            ToolCallId callId = ToolCallId.of("patch-" + index);
            ToolCall call = new ToolCall(callId, "apply_patch",
                    """
                    {"files":[{"path":"Main.java","expectedSha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","replacements":[{"oldText":"same","newText":"same"}]}]}""");
            ToolResult failure = ToolResult.failure("code.patch-rejected", "Patch makes no change: Main.java");
            messages.add(AgentMessage.assistant(MessageId.of("patch-assistant-" + index), "", List.of(call)));
            messages.add(AgentMessage.tool(MessageId.of("patch-tool-" + index), callId, failure.requireTextOnly(),
                    ToolResultFact.from("apply_patch", failure), Map.of()));
        }
        return List.copyOf(messages);
    }

    private static List<AgentMessage> invalidPatchArgumentsTranscript() {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system instructions"));
        messages.add(AgentMessage.user(MessageId.of("user"), "change Main.java"));
        List<String> arguments = List.of("{\"files\":[{\"path\":\"Main.java\",\"content\":\"partial",
                "{\"arguments\":\"{\\\"files\\\":[{\\\"path\\\":\\\"Main.java\\\"}]}\"}");
        List<String> details = List.of("Tool arguments is malformed or incomplete JSON",
                "unexpected root field(s) 'arguments'; missing required root field(s) 'files'");
        for (int index = 0; index < arguments.size(); index++) {
            ToolCallId callId = ToolCallId.of("invalid-patch-" + index);
            ToolCall call = new ToolCall(callId, "apply_patch", arguments.get(index));
            ToolResult failure = ToolResult.failure("TOOL_ARGUMENTS_INVALID", details.get(index));
            messages.add(AgentMessage.assistant(MessageId.of("invalid-assistant-" + index), "", List.of(call)));
            messages.add(AgentMessage.tool(MessageId.of("invalid-tool-" + index), callId, failure.requireTextOnly(),
                    ToolResultFact.from("apply_patch", failure), Map.of()));
        }
        return List.copyOf(messages);
    }

    private record Round(String arguments, String result) {}
}
