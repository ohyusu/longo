package io.github.ohyusu.longo.producthost.context;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class GuidanceMessageIdentityTest {
    @Test
    void budgetGuidanceAcceptsTheFullPublicRunIdentityWithoutAliasingShortIds() {
        assertIdentityBoundary(GuidanceMessageIdentityTest::budget);
    }

    @Test
    void outcomeGuidanceAcceptsTheFullPublicTurnIdentityAndBindsItsPurpose() {
        assertIdentityBoundary(GuidanceMessageIdentityTest::outcome);
        String identity = "r".repeat(160);
        assertThat(outcome(identity).id()).isNotEqualTo(budget(identity).id());
    }

    private static void assertIdentityBoundary(Function<String, AgentMessage> project) {
        for (String identity : List.of("r", "r".repeat(145), "r".repeat(146), "r".repeat(160))) {
            MessageId derived = project.apply(identity).id();
            assertThat(derived.value()).matches("product-guidance-[0-9a-f]{64}");
            assertThat(project.apply(identity).id()).isEqualTo(derived);
            assertThat(project.apply(derived.value()).id()).isNotEqualTo(derived);
        }

        String longIdentity = "r".repeat(159) + "a";
        assertThat(project.apply(longIdentity).id())
            .isNotEqualTo(project.apply("r".repeat(159) + "b").id());
        assertThat(project.apply("r".repeat(159) + "\uD800").id())
            .isNotEqualTo(project.apply("r".repeat(159) + "\uD801").id());
        assertThat(project.apply("r").id()).isNotEqualTo(project.apply("rr").id());
    }

    private static AgentMessage budget(String runId) {
        var context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of(runId), TurnId.of("turn"), Instant.MAX)
            .cumulativeUsage(ModelUsage.tokens(600_000, 1))
            .runLimits(RunLimits.builder().maxProviderTurns(16).maxInputTokens(1_000_000).build())
            .build();
        return new CumulativeBudgetGuidanceProjector()
            .project(List.of(AgentMessage.user(MessageId.of("user"), "fix the bug")), context)
            .toCompletableFuture().join().get(1);
    }

    private static AgentMessage outcome(String turnId) {
        ToolCallId callId = ToolCallId.of("call");
        var messages = List.of(
            AgentMessage.user(MessageId.of("user"), "fix the bug"),
            AgentMessage.assistant(MessageId.of("assistant"), "",
                List.of(new ToolCall(callId, "run_command", "{}"))),
            AgentMessage.tool(MessageId.of("tool"), callId, "verified",
                ToolResultFact.from("run_command", ToolResult.success("verified")), Map.of()));
        var context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of(turnId), Instant.MAX)
            .build();
        return new RunOutcomeGuidanceProjector()
            .project(messages, context).toCompletableFuture().join().get(messages.size());
    }
}
