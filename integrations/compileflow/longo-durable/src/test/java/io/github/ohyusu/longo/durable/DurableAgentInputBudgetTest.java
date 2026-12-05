package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentHistory;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Duration;
import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DurableAgentInputBudgetTest {
    @Test
    void oversizedModelUniverseIsRejectedBeforeReadingElements() {
        var fixture = new Fixture();
        var models = new ReadCountingList<>(257, fixture.model);
        assertThatThrownBy(() -> fixture.deployment(models, List.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("models must not exceed 256");
        assertThat(models.elementReads).isZero();
    }

    @Test
    void oversizedToolUniverseIsRejectedBeforeReadingElements() {
        var fixture = new Fixture();
        var tools = new ReadCountingList<>(4_097, fixture.tool);
        assertThatThrownBy(() -> fixture.deployment(List.of(fixture.model), tools))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("tools must not exceed 4096");
        assertThat(tools.elementReads).isZero();
    }

    @Test
    void oversizedInvocationHistoryIsRejectedBeforeReadingElements() {
        var messages = oversizedHistory();
        assertThatThrownBy(() -> new DurableAgentInvocationHistory(SessionId.of("history"), 65_537, messages))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Invocation history has an invalid snapshot bound");
        assertThat(messages.elementReads).isZero();
    }

    @Test
    void oversizedSessionSnapshotIsRejectedBeforeReadingElements() {
        var messages = oversizedHistory();
        assertThatThrownBy(() -> new DurableAgentSessionBinding(
                SessionId.of("history"), new InMemorySessionStore(), 65_537, messages))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Session binding has an invalid snapshot bound");
        assertThat(messages.elementReads).isZero();
    }

    @Test
    void oversizedSessionInputFactIsRejectedBeforeReadingElements() {
        var messages = oversizedHistory();
        assertThatThrownBy(() -> PostgresDurableAgentHistory.inputFact(messages, 0))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Session input requires bounded USER messages");
        assertThat(messages.elementReads).isZero();
    }

    private static ReadCountingList<AgentMessage> oversizedHistory() {
        return new ReadCountingList<>(65_537, AgentMessage.user(MessageId.of("message"), "History"));
    }

    /** Stable legal List whose reads reveal work performed before count rejection. */
    private static final class ReadCountingList<T> extends AbstractList<T> {
        private final int count;
        private final T value;
        private int elementReads;

        private ReadCountingList(int count, T value) {
            this.count = count;
            this.value = value;
        }

        @Override
        public int size() {
            return count;
        }

        @Override
        public T get(int index) {
            Objects.checkIndex(index, count);
            elementReads++;
            return value;
        }
    }

    private static final class Fixture {
        private final Agent agent = Agent.builder().id("budget").version("1").instructions("Answer")
            .model(new ScriptedModel("model")).build();
        private final AgentHarness harness = AgentHarness.builder().build();
        private final DurableModelBinding model = DurableModelBinding.agentDefault(agent, "a".repeat(64));
        private final Tool executable = new Tool(ToolSpec.builder("lookup").description("Lookup").build(),
            EffectKind.READ_ONLY, Duration.ofSeconds(1),
            (invocation, context) -> CompletableFuture.completedFuture(ToolResult.success("unused")));
        private final DurableToolBinding tool = DurableToolBinding.manual(
            new ResolvedTool(ContributionIdentity.of("tools", "1"), executable), "b".repeat(64),
            (invocation, context) -> ToolResult.success("unused"));

        private DurableAgentDeployment deployment(List<DurableModelBinding> models, List<DurableToolBinding> tools) {
            return new DurableAgentDeployment(agent, harness, "0".repeat(64), models, tools,
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        }
    }
}
