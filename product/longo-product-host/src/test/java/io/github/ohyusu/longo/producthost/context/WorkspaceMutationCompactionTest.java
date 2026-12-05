package io.github.ohyusu.longo.producthost.context;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.CodeAgent;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgentRunner;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceMutationCompactionTest {
    @TempDir
    Path root;

    @Test
    void defaultCompactionRevokesTheOldReadBasisAndAFreshFullReadRestoresIt() throws Exception {
        String original = "begin\n" + "x".repeat(56_000) + "\nkeep\n";
        Files.writeString(root.resolve("target.txt"), original);
        Files.writeString(root.resolve("recent-one.txt"), "a".repeat(56_000));
        Files.writeString(root.resolve("recent-two.txt"), "b".repeat(56_000));
        Map<String, Object> replacement = Map.of("path", "target.txt",
                "expectedSha256", CodeDigests.sha256(original), "content", "replacement\n");
        ScriptedModel model = new ScriptedModel("compaction-mutation-fixture")
            .enqueue(toolTurn("target-read", "read_file", Map.of("path", "target.txt")))
            .enqueue(toolTurn("recent-one", "read_file", Map.of("path", "recent-one.txt")))
            .enqueue(toolTurn("recent-two", "read_file", Map.of("path", "recent-two.txt")))
            .enqueue(toolTurn("blocked-write", "write_file", replacement))
            .enqueue(toolTurn("fresh-read", "read_file", Map.of("path", "target.txt")))
            .enqueue(toolTurn("allowed-write", "write_file", replacement))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("done"), "done", List.of())));
        AgentHarness harness = AgentHarness.builder()
            .contextProjector(new ToolResultCompactionProjector(80_000, 8_192))
            .build();

        try (CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(root.resolve(".artifacts")).build();
                HarnessAgentRunner runner = new HarnessAgentRunner(harness, AgentRunnerOptions.builder().build())) {
            AgentResult result = runner.run(CodeAgent.create(model, workspace), AgentRequest.text("Update target.txt"));

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(model.requests()).hasSize(7);
            AgentMessage initiallyVisible = observation(model.requests().get(1), "target-read");
            assertThat(CodeJson.object(initiallyVisible.toolResultPayload().orElseThrow()
                    .structuredJson().orElseThrow()).get("content").stringValue()).isEqualTo(original);

            AgentMessage projected = observation(model.requests().get(3), "target-read");
            assertThat(projected.toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(projected.toolResult().orElseThrow().admission()).isEqualTo(ToolResult.ResultAdmission.ACCEPTED);
            assertThat(projected.toolResultPayload().orElseThrow().structuredJson()).isEmpty();
            assertThat(projected.toolResultPayload().orElseThrow().requireTextOnly())
                .contains("[Longo projected prior tool result]", "original_sha256=");
            assertThat(projected.metadata()).containsEntry("context.projected", "true");

            AgentMessage denied = observation(model.requests().get(4), "blocked-write");
            assertThat(denied.toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(denied.toolResult().orElseThrow().errorCode())
                .isEqualTo("code.full-replacement-evidence-required");
            AgentMessage fresh = observation(model.requests().get(5), "fresh-read");
            assertThat(CodeJson.object(fresh.toolResultPayload().orElseThrow()
                    .structuredJson().orElseThrow()).get("content").stringValue()).isEqualTo(original);
            assertThat(observation(model.requests().get(6), "allowed-write").toolResult().orElseThrow().outcome())
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(Files.readString(root.resolve("target.txt"))).isEqualTo("replacement\n");
        }
    }

    private static ModelResponse toolTurn(String id, String tool, Map<String, ?> arguments) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("assistant-" + id), "",
                List.of(new ToolCall(ToolCallId.of(id), tool, CodeJson.write(arguments)))));
    }

    private static AgentMessage observation(ModelRequest request, String callId) {
        return request.messages().stream()
            .filter(message -> message.inResponseTo().equals(Optional.of(ToolCallId.of(callId))))
            .findFirst().orElseThrow();
    }
}
