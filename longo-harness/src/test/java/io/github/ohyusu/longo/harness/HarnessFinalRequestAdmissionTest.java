package io.github.ohyusu.longo.harness;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContextManifest;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepAdmissionGate;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Public execution checks over the whole final input, with an independent Provider-entry oracle. */
class HarnessFinalRequestAdmissionTest {
    private static final long REQUEST_BYTES = 4_096;
    // The canonical identity frames UTF-16 code units, not UTF-8 wire bytes or tokens.
    // This single field alone contributes 6,000 canonical text bytes before framing.
    private static final String DENSE_INPUT = "界".repeat(3_000);
    private static final String OUTPUT_SCHEMA =
            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";

    enum InputDomain {
        INSTRUCTIONS, CURRENT_INPUT, CONTEXT, TOOL_SCHEMA, OPTIONS, OUTPUT_SCHEMA
    }

    @ParameterizedTest
    @EnumSource(InputDomain.class)
    void oversizedFinalInputNeverEntersProvider(InputDomain domain) {
        var providerCalls = new AtomicInteger();
        var gateCalls = new AtomicInteger();
        Agent agent = agent(model(providerCalls, ignored -> {}), domain);
        AgentHarness harness = AgentHarness.builder()
                .maxRequestBytes(REQUEST_BYTES)
                .contextContributor(source(expand(domain, InputDomain.CONTEXT, "retained context")))
                .modelOptionsContributor(options(Map.of("routing",
                        expand(domain, InputDomain.OPTIONS, "route-a"))))
                .stepAdmissionGate(gate(snapshot -> {
                    gateCalls.incrementAndGet();
                    return AdmissionDecision.accept();
                }))
                .build();
        try (var runner = new HarnessAgentRunner(harness, AgentRunnerOptions.defaults())) {
            var result = runner.run(agent,
                    AgentRequest.text(expand(domain, InputDomain.CURRENT_INPUT, "current question")));
            assertThat(result.termination()).isEqualTo(RunTermination.HOST_FAILURE);
            assertThat(result.terminalFailure().orElseThrow().reasonCode())
                    .isEqualTo("harness.request-byte-limit");
            assertThat(providerCalls).hasValue(0);
            assertThat(gateCalls).hasValue(0);
        }
    }

    @Test
    void finalProjectionOptionsSchemaAndEvidenceDescribeTheRequestActuallyDispatched() {
        var providerCalls = new AtomicInteger();
        var admitted = new AtomicReference<HarnessStepSnapshot>();
        var mutableOptions = new LinkedHashMap<String, Object>();
        mutableOptions.put("routing", "route-a");
        mutableOptions.put("max_output_tokens", 128);
        Agent agent = agent(model(providerCalls, actual -> {
            HarnessStepSnapshot snapshot = admitted.get();
            assertThat(snapshot).isNotNull();
            assertThat(actual).isEqualTo(snapshot.providerRequest());
            assertThat(actual.messages()).extracting(AgentMessage::role)
                    .containsExactly(MessageRole.SYSTEM, MessageRole.USER, MessageRole.CONTEXT);
            assertThat(actual.messages()).extracting(AgentMessage::requireTextOnly)
                    .containsExactly("rules", "current question", "short selected context");
            assertThat(actual.options()).containsEntry("routing", "route-a")
                    .containsEntry("max_output_tokens", 128)
                    .containsEntry("agent-option", "locked");
            assertThat(actual.tools()).singleElement().satisfies(tool -> {
                assertThat(tool.name()).isEqualTo("lookup");
                assertThat(tool.inputContract()).isEqualTo(agentTool(null).spec().inputContract());
            });
            assertThat(actual.outputSchema()).contains(new JsonOutputSchema("answer", "answer schema", OUTPUT_SCHEMA));
            assertThat(snapshot.manifest().messages().get(2).origin())
                    .isEqualTo(ContextManifest.Origin.PROJECTED);
            assertThat(snapshot.manifest().context()).singleElement()
                    .satisfies(item -> assertThat(item.retainedUnchanged()).isFalse());
            assertThat(snapshot.manifest().omittedMessages()).hasSize(1);
            assertThat(snapshot.manifest().requestEvidence().canonicalBytes()).isLessThan(REQUEST_BYTES);
            assertThat(snapshot.explain()).doesNotContain("secret original context");
        }), null);
        AgentHarness harness = AgentHarness.builder()
                .maxRequestBytes(REQUEST_BYTES)
                .contextContributor(source("secret original context"))
                .contextProjector(new ContextProjector() {
                    @Override
                    public ContributionIdentity identity() {
                        return ContributionIdentity.of("select-context", "1");
                    }

                    @Override
                    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,
                            HarnessStepContext context) {
                        AgentMessage original = messages.get(2);
                        return CompletableFuture.completedFuture(List.of(messages.get(0), messages.get(1),
                                AgentMessage.context(original.id(), "short selected context", original.metadata())));
                    }
                })
                .modelOptionsContributor(options(mutableOptions))
                .stepAdmissionGate(gate(snapshot -> {
                    admitted.set(snapshot);
                    mutableOptions.put("routing", "changed after freeze");
                    return AdmissionDecision.accept();
                }))
                .build();
        try (var runner = new HarnessAgentRunner(harness, AgentRunnerOptions.defaults())) {
            var result = runner.run(agent, AgentRequest.text("current question"));
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("{}");
            assertThat(providerCalls).hasValue(1);
            assertThat(result.usage().inputTokensReported()).isFalse();
            assertThat(result.usage().outputTokensReported()).isFalse();
            assertThat(result.usage().costReported()).isFalse();
            assertThat(result.messages()).noneMatch(message -> message.role() == MessageRole.CONTEXT);
        }
    }

    @Test
    void hostWindowGateSeesFinalOutputReserveAndCanRejectWithoutProviderDispatch() {
        var providerCalls = new AtomicInteger();
        var gateCalls = new AtomicInteger();
        Agent agent = agent(model(providerCalls, ignored -> {}), null);
        AgentHarness harness = AgentHarness.builder()
                .maxRequestBytes(REQUEST_BYTES)
                .contextContributor(source("retained context"))
                .modelOptionsContributor(options(Map.of("max_output_tokens", 512)))
                .stepAdmissionGate(gate(snapshot -> {
                    gateCalls.incrementAndGet();
                    assertThat(snapshot.providerRequest().options()).containsEntry("max_output_tokens", 512);
                    assertThat(snapshot.providerRequest().tools()).hasSize(1);
                    assertThat(snapshot.providerRequest().outputSchema()).isPresent();
                    assertThat(snapshot.providerRequest().messages()).hasSize(3);
                    return AdmissionDecision.reject("host.model-window-exceeded",
                            "The selected model's final input and output reserve exceed its window");
                }))
                .build();
        try (var runner = new HarnessAgentRunner(harness, AgentRunnerOptions.defaults())) {
            var result = runner.run(agent, AgentRequest.text("current question"));
            assertThat(result.terminalFailure().orElseThrow().reasonCode())
                    .isEqualTo("host.model-window-exceeded");
            assertThat(providerCalls).hasValue(0);
            assertThat(gateCalls).hasValue(1);
        }
    }

    private static Agent agent(AgentModel model, InputDomain expanded) {
        return Agent.builder().id("final-request")
                .instructions(expand(expanded, InputDomain.INSTRUCTIONS, "rules"))
                .model(model).tool(agentTool(expanded))
                .modelOptions(Map.of("agent-option", "locked"))
                .outputSchema(new JsonOutputSchema("answer",
                        expand(expanded, InputDomain.OUTPUT_SCHEMA, "answer schema"), OUTPUT_SCHEMA))
                .build();
    }

    private static Tool agentTool(InputDomain expanded) {
        String description = expand(expanded, InputDomain.TOOL_SCHEMA, "query");
        String schema = "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"description\":\""
                + description + "\"}}}";
        return new Tool(ToolSpec.builder("lookup").description("Lookup facts").inputSchema(schema).build(),
                EffectKind.READ_ONLY, Duration.ofSeconds(5),
                (invocation, context) -> CompletableFuture.completedFuture(ToolResult.success("unused")));
    }

    private static String expand(InputDomain selected, InputDomain field, String baseline) {
        return selected == field ? DENSE_INPUT : baseline;
    }

    private static ContextContributor source(String text) {
        return new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("context-source", "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                return CompletableFuture.completedFuture(
                        List.of(ContextItem.builder("item", text, Instant.now()).build()));
            }
        };
    }

    private static ModelOptionsContributor options(Map<String, Object> values) {
        return new ModelOptionsContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("model-options", "1");
            }

            @Override
            public CompletionStage<Map<String, Object>> contribute(ResolvedModel model, Map<String, Object> locked,
                    HarnessStepContext context) {
                return CompletableFuture.completedFuture(values);
            }
        };
    }

    private static HarnessStepAdmissionGate gate(
            java.util.function.Function<HarnessStepSnapshot, AdmissionDecision> decision) {
        return new HarnessStepAdmissionGate() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("final-input-gate", "1");
            }

            @Override
            public CompletionStage<AdmissionDecision> admit(Agent agent, HarnessStepSnapshot snapshot,
                    HarnessStepContext context) {
                return CompletableFuture.completedFuture(decision.apply(snapshot));
            }
        };
    }

    private static AgentModel model(AtomicInteger calls, Consumer<ModelRequest> inspect) {
        return new AgentModel() {
            @Override
            public String id() {
                return "controlled-provider";
            }

            @Override
            public ModelCapabilities capabilities() {
                return new ModelCapabilities(true, true);
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                calls.incrementAndGet();
                inspect.accept(request);
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(MessageId.of("answer"), "{}", List.of()),
                        Optional.empty(), ModelResponseStatus.COMPLETE, "stop", ModelUsage.unreported(), Map.of()));
            }
        };
    }
}
