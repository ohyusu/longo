package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunStepBindingTest {
    @Test
    void rejectsASecondConversationTruth() {
        AgentMessage system = AgentMessage.system(MessageId.of("system"), "system");
        AgentMessage user = AgentMessage.user(MessageId.of("user"), "user");
        ModelRequest request = new ModelRequest(List.of(system, user), List.of(), Map.of(), Optional.empty());

        assertThatThrownBy(() -> new RunStepBinding(agent(), List.of(system), request, "snapshot"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must exactly match");
    }

    @Test
    void rejectsAnExecutableToolThatWasNotAdvertisedToTheProvider() {
        AgentMessage system = AgentMessage.system(MessageId.of("system"), "system");
        Tool dangerous = Tool
            .builder("dangerous")
            .description("Perform a dangerous write")
            .effect(EffectKind.WRITE)
            .synchronous((invocation, context) -> ToolResult.success("must not execute"))
            .build();
        Agent exact = Agent
            .builder()
            .id("agent")
            .instructions("system")
            .model(model(ModelCapabilities.toolCallingModel()))
            .tool(dangerous)
            .build();
        ModelRequest unadvertised = new ModelRequest(List.of(system), List.of(), Map.of(), Optional.empty());

        assertThatThrownBy(() -> new RunStepBinding(exact, List.of(system), unadvertised, "snapshot"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("executable Agent capabilities");
    }

    @Test
    void rejectsProviderOptionsThatDifferFromTheExecutableAgent() {
        AgentMessage system = AgentMessage.system(MessageId.of("system"), "system");
        Agent exact = Agent
            .builder()
            .id("agent")
            .instructions("system")
            .model(model(ModelCapabilities.minimal()))
            .modelOptions(Map.of("temperature", 0))
            .build();
        ModelRequest differentOptions = new ModelRequest(List.of(system), List.of(), Map.of(), Optional.empty());

        assertThatThrownBy(() -> new RunStepBinding(exact, List.of(system), differentOptions, "snapshot"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("executable Agent capabilities");
    }

    private static Agent agent() {
        return Agent.builder().id("agent").instructions("system").model(model(ModelCapabilities.minimal())).build();
    }

    private static AgentModel model(ModelCapabilities capabilities) {
        return new AgentModel() {
            @Override
            public String id() {
                return "model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return capabilities;
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                throw new UnsupportedOperationException("not dispatched by this contract test");
            }
        };
    }
}
