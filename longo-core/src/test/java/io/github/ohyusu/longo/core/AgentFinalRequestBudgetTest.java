package io.github.ohyusu.longo.core;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The public Runner budgets every part of its final request before the Provider is entered. */
@Timeout(10)
class AgentFinalRequestBudgetTest {
    @ParameterizedTest
    @EnumSource(InputSurface.class)
    void oversizedDeclarationsCannotBypassAdmissionAndLegalDeclarationsReachTheProviderUnchanged(
            InputSurface surface) {
        RunLimits limits = RunLimits.builder().maxInputCharacters(1_024).build();
        AgentRequest request = AgentRequest.text("input").withLimits(limits);
        RecordingModel blocked = new RecordingModel();
        RecordingModel allowed = new RecordingModel();
        try (AgentRunner runner = AgentRunners.create()) {
            AgentResult rejected = runner.run(definition(blocked, surface, "x".repeat(4_096)), request);

            assertThat(rejected.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(rejected.terminalFailure()).get()
                .satisfies(failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-characters"));
            assertThat(blocked.requests).isEmpty();

            AgentResult accepted = runner.run(definition(allowed, surface, "bounded"), request);

            assertThat(accepted.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(allowed.requests).singleElement().satisfies(providerRequest -> {
                assertThat(providerRequest.messages()).extracting(AgentMessage::requireTextOnly)
                    .containsExactly("Answer", "input");
                surface.assertPreserved(providerRequest, "bounded");
            });
        }
    }

    private static Agent definition(RecordingModel model, InputSurface surface, String value) {
        Agent.Builder builder = Agent.builder().id("final-request-budget").instructions("Answer").model(model);
        switch (surface) {
            case TOOL_INPUT_SCHEMA -> builder.tool(tool().inputSchema(schema(value)).build());
            case TOOL_OUTPUT_SCHEMA -> builder.tool(tool().outputSchema(schema(value)).build());
            case FINAL_OUTPUT_SCHEMA -> builder.outputSchema("Result", schema(value));
            case NESTED_OPTIONS -> builder.modelOptions(options(value));
        }
        return builder.build();
    }

    private static Tool.Builder tool() {
        return Tool.builder("inspect").description("Inspect").effect(EffectKind.READ_ONLY)
            .handler((invocation, context) -> {
                throw new AssertionError("The fixture never requests a Tool");
            });
    }

    private static String schema(String description) {
        return "{\"type\":\"object\",\"description\":\"" + description + "\"}";
    }

    private static Map<String, Object> options(String value) {
        return Map.of("request", List.of(Map.of("providerPrompt", value)));
    }

    private enum InputSurface {
        TOOL_INPUT_SCHEMA,
        TOOL_OUTPUT_SCHEMA,
        FINAL_OUTPUT_SCHEMA,
        NESTED_OPTIONS;

        void assertPreserved(ModelRequest request, String value) {
            switch (this) {
                case TOOL_INPUT_SCHEMA -> assertThat(request.tools()).singleElement().satisfies(tool ->
                    assertThat(tool.inputContract()).isEqualTo(ToolInputContract.jsonSchema(schema(value), JsonSchemaDialect.DRAFT_2020_12)));
                case TOOL_OUTPUT_SCHEMA -> assertThat(request.tools()).singleElement().satisfies(tool ->
                    assertThat(tool.outputJsonSchema()).contains(schema(value)));
                case FINAL_OUTPUT_SCHEMA -> assertThat(request.outputSchema()).get()
                    .satisfies(output -> assertThat(output.schema()).isEqualTo(schema(value)));
                case NESTED_OPTIONS -> assertThat(request.options()).isEqualTo(options(value));
            }
        }
    }

    private static final class RecordingModel implements AgentModel {
        private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public String id() {
            return "final-request-budget-provider";
        }

        @Override
        public ModelCapabilities capabilities() {
            return new ModelCapabilities(true, true);
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> events) {
            requests.add(request);
            return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("answer"), "{}", List.of())));
        }
    }
}
