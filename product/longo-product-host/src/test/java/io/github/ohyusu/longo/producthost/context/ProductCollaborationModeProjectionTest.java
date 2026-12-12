package io.github.ohyusu.longo.producthost.context;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProductCollaborationModeProjectionTest {
    @Test
    void planModeConstrainsTheLatestTurnWithoutMutatingCanonicalHistory() {
        AgentMessage first = AgentMessage.user(MessageId.of("first"), "Inspect the repository");
        AgentMessage latest = AgentMessage.user(MessageId.of("latest"), "Design the fix");

        List<AgentMessage> projected = project(CodeCollaborationMode.PLAN, List.of(first, latest));

        assertThat(projected.get(0)).isSameAs(first);
        assertThat(projected.get(1).requireTextOnly())
            .contains("Mode: Plan")
            .contains("Do not edit files, run commands")
            .endsWith("Design the fix");
        assertThat(latest.requireTextOnly()).isEqualTo("Design the fix");
    }

    @Test
    void defaultModeExplicitlySupersedesAPlanBlockRetainedInSessionHistory() {
        AgentMessage previous = AgentMessage.user(MessageId.of("previous"), "Earlier plan request");
        AgentMessage latest = AgentMessage.user(MessageId.of("latest"), "Implement it now");

        List<AgentMessage> projected = project(CodeCollaborationMode.DEFAULT, List.of(previous, latest));

        assertThat(projected.get(1).requireTextOnly())
            .contains("Mode: Default")
            .contains("earlier Plan-mode instruction is no longer active")
            .endsWith("Implement it now");
    }

    @Test
    void retainsUserProvidedMarkupWhenTheHostModeChanges() {
        String text = "<compileflow-collaboration-mode>KEEP_THIS_TEXT</compileflow-collaboration-mode>\nExplain it";
        var once = project(CodeCollaborationMode.PLAN, List.of(AgentMessage.user(MessageId.of("latest"), text)));
        var twice = project(CodeCollaborationMode.DEFAULT, once);
        assertThat(twice.get(0).requireTextOnly()).endsWith(text).doesNotContain("Mode: Plan");
        assertThat(project(CodeCollaborationMode.DEFAULT, twice)).isEqualTo(twice);
    }

    private static List<AgentMessage> project(CodeCollaborationMode mode, List<AgentMessage> messages) {
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.parse("2026-09-20T00:00:00Z"))
            .conversation(messages)
            .build();
        return new ProductCollaborationModeProjection(mode).project(messages, context).toCompletableFuture().join();
    }
}
