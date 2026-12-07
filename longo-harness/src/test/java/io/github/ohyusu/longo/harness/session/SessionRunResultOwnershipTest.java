package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Agent;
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
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionRunResultOwnershipTest {
    @Test
    void closeCanReachTheRunWhileHostSubmissionIsStillInProgress() throws Exception {
        var callers = Executors.newFixedThreadPool(2);
        var entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var options = AgentRunnerOptions.builder().executor(task -> {
            entered.countDown();
            release.join();
            task.run();
        }).build();
        var runner = new SessionAgentRunner(SessionId.of("closing"), new InMemorySessionStore(), options);
        var calls = new AtomicInteger();
        var agent = definition(calls);
        try {
            var start = callers.submit(() -> runner.start(agent, AgentRequest.text("first")));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = callers.submit(() -> org.assertj.core.api.Assertions.catchThrowable(
                    () -> runner.start(agent, AgentRequest.text("second"))));
            assertThat(second.get(5, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
            callers.submit(runner::close).get(5, TimeUnit.SECONDS);
            release.complete(null);
            start.get(5, TimeUnit.SECONDS).await();
            assertThat(calls).hasValue(0);
        } finally {
            release.complete(null);
            runner.close();
            callers.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(ObserverMutation.class)
    void changingAnObservationCannotFinishTheRunOrReleaseItsSession(ObserverMutation mutation) throws Exception {
        List<Runnable> queued = new ArrayList<>();
        AtomicInteger modelCalls = new AtomicInteger();
        Agent agent = definition(modelCalls);
        AgentRunnerOptions options = AgentRunnerOptions.builder().executor(queued::add).maxConcurrentRuns(2).build();
        try (SessionAgentRunner runner =
                new SessionAgentRunner(SessionId.of("result-owner"), new InMemorySessionStore(), options)) {
            var first = runner.start(agent, AgentRequest.text("first"));
            assertThatThrownBy(() -> runner.start(agent, AgentRequest.text("before mutation")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Session already has an active Agent Run");

            CompletableFuture<AgentResult> observation = first.result().toCompletableFuture();
            switch (mutation) {
                case CANCEL -> assertThat(observation.cancel(true)).isTrue();
                case COMPLETE -> assertThat(observation.complete(null)).isTrue();
                case FAIL -> assertThat(observation.completeExceptionally(new IllegalStateException("observer failed")))
                    .isTrue();
                case TIMEOUT -> observation
                    .orTimeout(1, TimeUnit.MILLISECONDS)
                    .handle((ignored, failure) -> null)
                    .get(5, TimeUnit.SECONDS);
            }

            assertThat(observation).isDone();
            assertThat(first.state()).isEqualTo(AgentRunState.CREATED);
            assertThat(first.result().toCompletableFuture()).isNotDone();
            assertThatThrownBy(() -> runner.start(agent, AgentRequest.text("after mutation")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Session already has an active Agent Run");
            assertThat(queued).hasSize(1);
            assertThat(modelCalls).hasValue(0);

            queued.remove(0).run();
            assertThat(first.result().toCompletableFuture().get(5, TimeUnit.SECONDS).text()).isEqualTo("answer-1");
            assertThat(first.state()).isEqualTo(AgentRunState.COMPLETED);

            var second = runner.start(agent, AgentRequest.text("successor"));
            assertThat(queued).hasSize(1);
            queued.remove(0).run();
            assertThat(second.result().toCompletableFuture().get(5, TimeUnit.SECONDS).text()).isEqualTo("answer-2");
            assertThat(modelCalls).hasValue(2);
        }
    }

    private static Agent definition(AtomicInteger calls) {
        return Agent
            .builder()
            .id("result-owner")
            .instructions("Answer the request")
            .model(new AgentModel() {
                @Override
                public String id() {
                    return "result-owner-model";
                }

                @Override
                public ModelCapabilities capabilities() {
                    return ModelCapabilities.minimal();
                }

                @Override
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> eventSink) {
                    int call = calls.incrementAndGet();
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                    "answer-" + call), "answer-" + call, List.of())));
                }
            })
            .build();
    }

    private enum ObserverMutation {
        CANCEL,
        TIMEOUT,
        COMPLETE,
        FAIL
    }
}
