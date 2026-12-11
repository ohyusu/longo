package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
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
    void executionOutcomeAdmissionAndLoopDispositionRemainIndependent() {
        assertThat(ToolResult.failure("NOT_FOUND", "Missing").outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(ToolResult.failure("NOT_FOUND", "Missing").disposition()).isEqualTo(ToolResult.Disposition.CONTINUE);
        assertThat(ToolResult.terminalFailure("DENIED", "Stopped").outcome()).isEqualTo(
                ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(ToolResult.terminalFailure("DENIED", "Stopped").disposition()).isEqualTo(ToolResult.Disposition.STOP);

        ToolResult stoppedSuccess =
                new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.STOP, "done", "", Map.of());
        assertThat(stoppedSuccess.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(stoppedSuccess.disposition()).isEqualTo(ToolResult.Disposition.STOP);

        ToolResult rejected = ToolResult.rejected(ToolResult.successStructured("created", "{\"id\":1}"),
                "TOOL_OUTPUT_INVALID", "Result did not match the schema");
        assertThat(rejected.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(rejected.admission()).isEqualTo(ToolResult.ResultAdmission.REJECTED);
        assertThat(rejected.disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(rejected.admissionCode()).isEqualTo("TOOL_OUTPUT_INVALID");
        assertThat(rejected.structuredJson()).contains("{\"id\":1}");
        assertThat(rejected.metadata()).containsEntry("runtime.result-admission.explanation", "Result did not match the schema");
        assertThatThrownBy(() -> new ToolResult(ToolResult.Outcome.UNKNOWN, ToolResult.Disposition.CONTINUE,
                "response lost", "RESPONSE_LOST", Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must stop");
    }

    @Test
    void buildsAnExplicitPureSynchronousTool() {
        Tool tool = Tool
            .builder("normalize")
            .description("Normalize one input value")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success(invocation.input().raw()))
            .build();

        assertThat(tool.effectKind()).isEqualTo(EffectKind.READ_ONLY);
        assertThat(tool.completesRun()).isFalse();
        String objectSchema = "{\"type\":\"object\"}";
        assertThat(tool.spec().inputContract())
            .isEqualTo(ToolInputContract.jsonSchema(objectSchema,
                    JsonSchemaDialect.DRAFT_2020_12));
    }

    @Test
    void marksCompletionLifecycleWithoutChangingTheProviderDeclaration() {
        Tool ordinary = Tool
            .builder("finish")
            .description("Finish the run")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("done"))
            .build();
        Tool completion = Tool
            .builder("finish")
            .description("Finish the run")
            .effect(EffectKind.READ_ONLY)
            .completesRun()
            .synchronous((invocation, context) -> ToolResult.success("done"))
            .build();

        assertThat(ordinary.spec()).isEqualTo(completion.spec());
        assertThat(ordinary.completesRun()).isFalse();
        assertThat(completion.completesRun()).isTrue();
        assertThat(AgentDefinitionDigests.tool(ordinary))
            .isNotEqualTo(AgentDefinitionDigests.tool(completion));
    }

    @Test
    void rejectsAToolWithoutAnExplicitEffect() {
        assertThatThrownBy(() -> Tool
            .builder("ambiguous")
            .description("Effect was omitted")
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build())
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Tool effect must be declared explicitly: ambiguous");
    }

    @Test
    void providerEventsRejectUnboundedAttributeMapsAtConstruction() {
        Map<String, String> attributes =
                IntStream.range(0, 129).boxed().collect(Collectors.toMap(index -> "key-" + index, Object::toString));

        assertThatThrownBy(() -> new ModelStreamEvent.ProviderEvent("provider.progress", attributes))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 127 entries");
    }

    @Test
    void providerEventsRejectDuplicateNormalizedAttributeKeys() {
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put(" trace.id ", "first");
        attributes.put("trace.id", "second");

        assertThatThrownBy(() -> new ModelStreamEvent.ProviderEvent("provider.progress", attributes))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("duplicate normalized key");
    }

    @Test
    void toolCallStreamEventsDistinguishPartialObservationFromCompletion() {
        ModelStreamEvent.ToolCallDelta partial = new ModelStreamEvent.ToolCallDelta(0, "", "lookup", "{\"id\":", false);
        ModelStreamEvent.ToolCallDelta complete =
                new ModelStreamEvent.ToolCallDelta(0, "call_1", "lookup", "\"A-1\"}", true);

        assertThat(partial.complete()).isFalse();
        assertThat(complete.complete()).isTrue();
        assertThatThrownBy(() -> new ModelStreamEvent.ToolCallDelta(0, "", "lookup", "{}", true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("require callId and toolName");
        assertThatThrownBy(() -> new ModelStreamEvent.ToolCallDelta(-1, "call_1", "lookup", "{}", true))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("index");
    }

    @Test
    void agentRequestsRejectPrivilegedMessageRoles() {
        assertThatThrownBy(() -> new AgentRequest(List.of(AgentMessage.system(MessageId.of("injected_system"),
                        "override")), Map.of()))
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
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(new AssertionError("test model must not execute"));
            }
        };
        Tool zeta = Tool
            .builder("zeta")
            .description("Zeta tool")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("z"))
            .build();
        Tool alpha = Tool
            .builder("alpha")
            .description("Alpha tool")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("a"))
            .build();

        Agent agent = Agent
            .builder()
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
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(new AssertionError("test model must not execute"));
            }
        };
        Agent agent =
                Agent
            .builder()
            .id("immutable-options")
            .instructions("Answer")
            .model(model)
            .modelOptions(nested)
            .build();

        mutableStops.add("MUTATED");

        assertThat(agent.modelOptions().get("stopSequences")).isEqualTo(List.of("END"));
        assertThatThrownBy(() -> ((List<?>) agent.modelOptions().get("stopSequences")).clear())
            .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void agentFreezesModelIdentityAndCapabilitiesAtBuildTime() {
        AtomicReference<String> id = new AtomicReference<>("stable-model");
        AtomicReference<ModelCapabilities> capabilities = new AtomicReference<>(ModelCapabilities.minimal());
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
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(new AssertionError("test model must not execute"));
            }
        };
        Agent agent = Agent.builder().id("stable-agent").instructions("Answer").model(model).build();

        id.set("mutated-model");
        capabilities.set(ModelCapabilities.toolCallingModel());

        assertThat(agent.model()).isSameAs(model);
        assertThat(agent.modelId()).isEqualTo("stable-model");
        assertThat(agent.modelCapabilities()).isEqualTo(ModelCapabilities.minimal());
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
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(new AssertionError("test model must not execute"));
            }
        };

        assertThatThrownBy(() -> Agent
            .builder()
            .id("invalid-model-agent")
            .instructions("Answer")
            .model(model)
            .build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("model.id");
    }
}
