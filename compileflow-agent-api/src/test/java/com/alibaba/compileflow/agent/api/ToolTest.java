package com.alibaba.compileflow.agent.api;

import com.alibaba.compileflow.agent.api.tool.EffectKind;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolTest {

    @Test
    void buildsPureSynchronousToolWithSafeDefaults() {
        Tool tool = Tool.builder("normalize")
                .description("Normalize one input value")
                .synchronous((invocation, context) ->
                        ToolResult.success(invocation.argumentsJson()))
                .build();

        assertThat(tool.spec().effect().kind()).isEqualTo(EffectKind.PURE);
        assertThat(tool.spec().inputJsonSchema())
                .isEqualTo("{\"type\":\"object\"}");
    }

    @Test
    void providerEventsRejectUnboundedAttributeMapsAtConstruction() {
        Map<String, String> attributes = IntStream.range(0, 129)
                .boxed()
                .collect(Collectors.toMap(index -> "key-" + index,
                        Object::toString));

        assertThatThrownBy(() -> new ModelStreamEvent.ProviderEvent(
                "provider.progress", attributes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 127 entries");
    }

    @Test
    void providerEventsRejectDuplicateNormalizedAttributeKeys() {
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put(" trace.id ", "first");
        attributes.put("trace.id", "second");

        assertThatThrownBy(() -> new ModelStreamEvent.ProviderEvent(
                "provider.progress", attributes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate normalized key");
    }

    @Test
    void toolCallStreamEventsDistinguishPartialObservationFromCompletion() {
        ModelStreamEvent.ToolCallDelta partial =
                new ModelStreamEvent.ToolCallDelta(
                        0, "", "lookup", "{\"id\":", false);
        ModelStreamEvent.ToolCallDelta complete =
                new ModelStreamEvent.ToolCallDelta(
                        0, "call_1", "lookup", "\"A-1\"}", true);

        assertThat(partial.complete()).isFalse();
        assertThat(complete.complete()).isTrue();
        assertThatThrownBy(() -> new ModelStreamEvent.ToolCallDelta(
                0, "", "lookup", "{}", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require callId and toolName");
        assertThatThrownBy(() -> new ModelStreamEvent.ToolCallDelta(
                -1, "call_1", "lookup", "{}", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("index");
    }

    @Test
    void agentRequestsRejectPrivilegedMessageRoles() {
        assertThatThrownBy(() -> new AgentRequest(
                java.util.List.of(AgentMessage.system(
                        MessageId.of("injected_system"), "override")),
                java.util.Optional.empty(),
                Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("USER role");
    }

    @Test
    void agentPreservesDeclaredToolOrderForProviderProjection() {
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "tool-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(
                        new AssertionError("test model must not execute"));
            }
        };
        Tool zeta = Tool.builder("zeta")
                .description("Zeta tool")
                .synchronous((invocation, context) ->
                        ToolResult.success("z"))
                .build();
        Tool alpha = Tool.builder("alpha")
                .description("Alpha tool")
                .synchronous((invocation, context) ->
                        ToolResult.success("a"))
                .build();

        Agent agent = Agent.builder()
                .id("ordered-agent")
                .instructions("Use tools")
                .model(model)
                .tools(List.of(zeta, alpha))
                .build();

        assertThat(agent.tools())
                .extracting(tool -> tool.spec().name())
                .containsExactly("zeta", "alpha");
    }

    @Test
    void agentDeepFreezesJsonLikeModelOptions() {
        List<String> mutableStops = new ArrayList<>(List.of("END"));
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("stopSequences", mutableStops);

        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "text-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(
                        new AssertionError("test model must not execute"));
            }
        };
        Agent agent = Agent.builder()
                .id("immutable-options")
                .instructions("Answer")
                .model(model)
                .modelOptions(nested)
                .build();

        mutableStops.add("MUTATED");

        assertThat(agent.modelOptions().get("stopSequences"))
                .isEqualTo(List.of("END"));
        assertThatThrownBy(() -> ((List<?>) agent.modelOptions()
                .get("stopSequences")).clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void agentFreezesModelIdentityAndCapabilitiesAtBuildTime() {
        AtomicReference<String> id = new AtomicReference<>("stable-model");
        AtomicReference<ModelCapabilities> capabilities =
                new AtomicReference<>(ModelCapabilities.minimal());
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return id.get();
            }

            @Override
            public ModelCapabilities capabilities() {
                return capabilities.get();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(
                        new AssertionError("test model must not execute"));
            }
        };
        Agent agent = Agent.builder()
                .id("stable-agent")
                .instructions("Answer")
                .model(model)
                .build();

        id.set("mutated-model");
        capabilities.set(ModelCapabilities.toolCallingModel());

        assertThat(agent.model()).isSameAs(model);
        assertThat(agent.modelId()).isEqualTo("stable-model");
        assertThat(agent.modelCapabilities())
                .isEqualTo(ModelCapabilities.minimal());
    }

    @Test
    void agentRejectsInvalidModelIdentityAtBuildTime() {
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return " ";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(
                        new AssertionError("test model must not execute"));
            }
        };

        assertThatThrownBy(() -> Agent.builder()
                .id("invalid-model-agent")
                .instructions("Answer")
                .model(model)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model.id");
    }
}
