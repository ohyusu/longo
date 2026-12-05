package io.github.ohyusu.longo.core.causal;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.core.OfflineJsonSchemaValidator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class AgentCausalReducerTest {
    private final RunLimits limits = RunLimits.defaults();
    private final OfflineJsonSchemaValidator schemas = new OfflineJsonSchemaValidator();
    private final Agent agent = Agent
        .builder()
        .id("causal-reducer")
        .instructions("Reduce exactly one observation")
        .model(new NoopModel())
        .build();

    @Test
    void admitsAndReservesACompleteToolBatchExactlyOnce() {
        AgentCausalReducer.ProviderTransition transition =
                reduce(response(ModelResponseStatus.COMPLETE, List.of(call())));

        AgentCausalReducer.ToolBatch batch = (AgentCausalReducer.ToolBatch) transition;
        assertThat(batch.truncated()).isFalse();
        assertThat(batch.observedState().messages()).hasSize(2);
        assertThat(batch.nextState().messages()).hasSize(3);
        assertThat(batch.nextState().phase()).isEqualTo(AgentLoopState.Phase.TOOLS_PENDING);
        assertThat(batch.nextState().toolCalls()).isEqualTo(1);
    }

    @Test
    void admitsIncompleteToolEvidenceButMarksItNonDispatchable() {
        AgentCausalReducer.ProviderTransition transition =
                reduce(response(ModelResponseStatus.INCOMPLETE, List.of(call())));

        AgentCausalReducer.ToolBatch batch = (AgentCausalReducer.ToolBatch) transition;
        assertThat(batch.truncated()).isTrue();
        assertThat(batch.nextState().phase()).isEqualTo(AgentLoopState.Phase.TOOLS_PENDING);
    }

    @Test
    void accountsRejectedToolResponsesWithoutAdmittingTheirMessage() {
        for (ModelResponseStatus status : List.of(ModelResponseStatus.REJECTED, ModelResponseStatus.UNKNOWN)) {
            AgentCausalReducer.ProviderTransition transition = reduce(response(status, List.of(call())));

            AgentCausalReducer.Rejected rejected = (AgentCausalReducer.Rejected) transition;
            assertThat(rejected.termination()).isEqualTo(RunTermination.MODEL_FAILURE);
            assertThat(rejected.observedState().messages()).hasSize(2);
            assertThat(rejected.observedState().usage().inputTokens()).isEqualTo(3);
        }
    }

    @Test
    void exposesAValidatedFinalCandidateWithoutCompletingIt() {
        AgentCausalReducer.ProviderTransition transition = reduce(response(ModelResponseStatus.COMPLETE, List.of()));

        AgentCausalReducer.FinalCandidate candidate = (AgentCausalReducer.FinalCandidate) transition;
        assertThat(candidate.candidate().message().requireTextOnly()).isEqualTo("done");
        assertThat(candidate.observedState().phase()).isEqualTo(AgentLoopState.Phase.PROVIDER_PENDING);
    }

    private AgentCausalReducer.ProviderTransition reduce(ModelResponse response) {
        AgentLoopState state = AgentLoopState
            .start(List.of(AgentMessage.system(MessageId.of("system"), "system"),
                    AgentMessage.user(MessageId.of("user"), "work")))
            .beginProviderTurn(limits);
        return AgentCausalReducer.reduce(agent, state, response, limits, schemas);
    }

    private static ModelResponse response(ModelResponseStatus status, List<ToolCall> calls) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("assistant"), "done", calls), Optional.empty(),
                status, status == ModelResponseStatus.COMPLETE ? "stop" : "other", ModelUsage.tokens(3, 2), Map.of());
    }

    private static ToolCall call() {
        return new ToolCall(ToolCallId.of("call"), "lookup", "{}");
    }

    private static final class NoopModel implements AgentModel {
        @Override
        public String id() {
            return "noop";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            return CompletableFuture.failedFuture(new AssertionError("Reducer tests must not dispatch a Model"));
        }
    }
}
