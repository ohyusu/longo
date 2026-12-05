package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertAll;

class FinalTextAdmissionContractTest {
    private static final int FINAL_TEXT_LIMIT = 4_194_304;
    private static final ModelUsage USAGE = new ModelUsage(17, 3, BigDecimal.ZERO);
    private static final RunLimits LIMITS = RunLimits.builder()
        .maxOutputCharacters(8 * 1024 * 1024).build();

    @Test
    void oversizedMultipartFinalIsRejectedBeforeCommitAndRetainsObservedUsage() {
        AgentMessage answer = answer(FINAL_TEXT_LIMIT + 1);
        List<AgentMessage> committed = new CopyOnWriteArrayList<>();
        AtomicReference<AgentResult> observed = new AtomicReference<>();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder().build())) {
            var handle = runner.start(agent(answer), AgentRequest.text("go").withLimits(LIMITS),
                    (runId, deadline, cancellation) -> committer(committed));
            Throwable failure = catchThrowable(
                    () -> observed.set(handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS)));

            assertAll(
                    () -> assertThat(failure).isNull(),
                    () -> assertThat(committed).isEmpty(),
                    () -> {
                        AgentResult result = observed.get();
                        assertThat(result).isNotNull();
                        assertThat(result.termination()).isEqualTo(RunTermination.MODEL_FAILURE);
                        assertThat(result.terminalFailure().orElseThrow().reasonCode())
                            .isEqualTo("model.final-output-too-large");
                        assertThat(result.text()).isEmpty();
                        assertThat(result.usage()).isEqualTo(USAGE);
                        assertThat(result.messages()).doesNotContain(answer);
                    });
        }
    }

    @Test
    void multipartFinalAtTheCarrierBoundaryIsCommittedAndReturnedLosslessly() throws Exception {
        AgentMessage answer = answer(FINAL_TEXT_LIMIT);
        List<AgentMessage> committed = new CopyOnWriteArrayList<>();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder().build())) {
            AgentResult result = runner.start(agent(answer), AgentRequest.text("go").withLimits(LIMITS),
                    (runId, deadline, cancellation) -> committer(committed))
                .result().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).hasSize(FINAL_TEXT_LIMIT).isEqualTo(answer.requireTextOnly());
            assertThat(result.usage()).isEqualTo(USAGE);
            assertThat(committed).containsExactly(answer);
        }
    }

    private static CausalCommitter committer(List<AgentMessage> committed) {
        return new CausalCommitter() {
            @Override
            public void commitFinal(AgentMessage message) {
                committed.add(message);
            }
        };
    }

    private static AgentMessage answer(int characters) {
        int firstPart = FINAL_TEXT_LIMIT / 2;
        return AgentMessage.builder(MessageId.of("multipart-answer"), MessageRole.ASSISTANT)
            .content(List.of(MessageContent.text("a".repeat(firstPart)),
                    MessageContent.text("b".repeat(characters - firstPart))))
            .build();
    }

    private static Agent agent(AgentMessage answer) {
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "final-text-contract-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return CompletableFuture.completedFuture(new ModelResponse(answer, Optional.empty(),
                        ModelResponseStatus.COMPLETE, "stop", USAGE, Map.of()));
            }
        };
        return Agent.builder().id("final-text-contract").instructions("Answer").model(model).build();
    }
}
