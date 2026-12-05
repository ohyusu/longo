package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class HarnessPresetsTest {
    @Test
    void bothPresetsRejectActualWriteDispatchEvenWhenHostGateWouldAccept() {
        for (boolean research : List.of(false, true)) {
            AtomicInteger hostChecks = new AtomicInteger();
            AtomicInteger handlers = new AtomicInteger();
            AgentRunnerOptions original =
                    AgentRunnerOptions
                .builder()
                .maxConcurrentRuns(7)
                .toolAdmissionGate(context -> {
                    hostChecks.incrementAndGet();
                    return CompletableFuture.completedFuture(AdmissionDecision.accept());
                })
                .build();
            AgentRunnerOptions preset =
                    research ? HarnessPresets.research(original) : HarnessPresets.businessReadOnly(original);
            assertThat(preset.maxConcurrentRuns()).isEqualTo(7);
            try (HarnessAgentRunner runner = new HarnessAgentRunner(AgentHarness.builder().build(), preset)) {
                var result = runner.run(agent(EffectKind.WRITE, handlers), AgentRequest.text("change external state"));
                assertThat(result.messages())
                    .anySatisfy(message -> assertThat(message.toolResult())
                        .hasValueSatisfying(fact -> assertThat(fact.errorCode())
                            .isEqualTo("harness.preset.write-rejected")));
            }
            assertThat(hostChecks).hasValue(0);
            assertThat(handlers).hasValue(0);
        }
    }

    @Test
    void readOnlyToolsExecuteButHostRestrictionsStillApply() {
        AtomicInteger allowed = new AtomicInteger();
        try (HarnessAgentRunner runner =
                new HarnessAgentRunner(AgentHarness.builder().build(), HarnessPresets.research())) {
            runner.run(agent(EffectKind.READ_ONLY, allowed), AgentRequest.text("read"));
        }
        assertThat(allowed).hasValue(1);
        AtomicInteger blocked = new AtomicInteger();
        var host = AgentRunnerOptions
            .builder()
            .toolAdmissionGate(context -> CompletableFuture.completedFuture(AdmissionDecision.reject("host.denied",
                    "Restricted resource")))
            .build();
        try (HarnessAgentRunner runner =
                new HarnessAgentRunner(AgentHarness.builder().build(), HarnessPresets.businessReadOnly(host))) {
            runner.run(agent(EffectKind.READ_ONLY, blocked), AgentRequest.text("read restricted"));
        }
        assertThat(blocked).hasValue(0);
    }

    @Test
    void malformedHostGateCannotTurnIntoAcceptance() {
        AtomicInteger handlers = new AtomicInteger();
        var host = AgentRunnerOptions
            .builder()
            .toolAdmissionGate(context -> null)
            .build();
        try (HarnessAgentRunner runner =
                new HarnessAgentRunner(AgentHarness.builder().build(), HarnessPresets.businessReadOnly(host))) {
            runner.run(agent(EffectKind.READ_ONLY, handlers), AgentRequest.text("read"));
        }
        assertThat(handlers).hasValue(0);
    }

    private static Agent agent(EffectKind effect, AtomicInteger handlers) {
        Tool tool = Tool
            .builder("operation")
            .description("host operation")
            .effect(effect)
            .synchronous((call, context) -> {
                handlers.incrementAndGet();
                return ToolResult.success("done");
            })
            .build();
        AtomicInteger turns = new AtomicInteger();
        AgentModel model = new AgentModel() {
            public String id() {
                return "preset-model";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                return CompletableFuture.completedFuture(ModelResponse.completed(
                        turns.incrementAndGet() == 1
                        ? AgentMessage.assistant(MessageId.of("call"), "",
                                List.of(new ToolCall(ToolCallId.of("operation-call"), "operation", "{}")))
                        : AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
            }
        };
        return Agent
            .builder()
            .id("preset-agent")
            .instructions("Use the operation")
            .model(model)
            .tool(tool)
            .build();
    }
}
