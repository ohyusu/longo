package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CumulativeBudgetGuidanceProjectorTest {
    private final CumulativeBudgetGuidanceProjector projector = new CumulativeBudgetGuidanceProjector();

    @Test
    void addsConvergenceGuidanceAfterCumulativeOrTurnPressure() {
        AgentMessage user = AgentMessage.user(MessageId.of("user"), "fix the bug");
        AgentMessage assistant = AgentMessage.assistant(MessageId.of("assistant"), "investigating", List.of());
        List<AgentMessage> messages = List.of(user, assistant);

        assertThat(project(messages, context(ModelUsage.tokens(599_999, 1), 7))).isSameAs(messages);
        assertThat(project(messages, context(ModelUsage.unreported(), 7))).isSameAs(messages);

        List<AgentMessage> elevated = project(messages, context(ModelUsage.tokens(600_000, 1), 7));
        assertThat(elevated).hasSize(3);
        assertThat(elevated.get(1).requireTextOnly()).contains("pressure is active").contains("falsifiable");
        assertThat(elevated.get(1).metadata()).containsEntry("context.pressure", "active");
        assertThat(elevated.get(2)).isSameAs(assistant);

        List<AgentMessage> turnElevated = project(messages, context(ModelUsage.unreported(), 8));
        assertThat(turnElevated.get(1)).isEqualTo(elevated.get(1));

        List<AgentMessage> inputCritical = project(messages, context(ModelUsage.tokens(800_000, 1), 9));
        assertThat(inputCritical.get(1)).isEqualTo(elevated.get(1));

        List<AgentMessage> turnCritical = project(messages, context(ModelUsage.unreported(), 12));
        assertThat(turnCritical.get(1)).isEqualTo(elevated.get(1));
    }

    private List<AgentMessage> project(List<AgentMessage> messages, HarnessStepContext context) {
        return projector.project(messages, context).toCompletableFuture().join();
    }

    private static HarnessStepContext context(ModelUsage usage, int turn) {
        return HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn-" + turn), Instant.MAX)
            .providerTurnNumber(turn)
            .cumulativeUsage(usage)
            .runLimits(RunLimits.builder().maxProviderTurns(16).maxInputTokens(1_000_000).build())
            .build();
    }
}
