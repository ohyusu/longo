package io.github.ohyusu.longo.testkit;

import io.github.ohyusu.longo.api.event.EventCode;
import java.util.Collections;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.CausalCommitterFactory;
import io.github.ohyusu.longo.core.interpreter.CausalCommitter;
import io.github.ohyusu.longo.core.interpreter.AgentLoopRunner;
import io.github.ohyusu.longo.core.interpreter.RunControlInbox;
import io.github.ohyusu.longo.core.interpreter.RunStepMaterializer;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentLoopControlLinearizationTest {
    @Test
    void followUpRunsAfterTheCurrentCandidateAnswer() throws Exception {
        ControllableModel model = new ControllableModel();

        try (AgentRunner runner = AgentRunners.create()) {
            AgentRunHandle handle = runner.start(definition(model), request("initial"));
            EventProbe events = new EventProbe();
            handle.events().subscribe(events);
            model.awaitFirstCall();

            ControlResult control =
                    handle
                .followUp(user("follow_up", "after the answer"))
                .toCompletableFuture()
                .get(1, TimeUnit.SECONDS);
            model.completeFirst("candidate");
            AgentResult result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
            events.await(Duration.ofSeconds(1));

            assertThat(control.accepted()).isTrue();
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("answer-2");
            assertThat(model.requests()).hasSize(2);
            assertThat(texts(model.requests().get(1))).containsSubsequence("initial", "candidate", "after the answer");
            assertThat(events.codes()).containsSubsequence(AgentEventCodes.FOLLOW_UP_ACCEPTED,
                    AgentEventCodes.FOLLOW_UP_CONSUMED);
            assertControlIdentity(events, AgentEventCodes.FOLLOW_UP_ACCEPTED, AgentEventCodes.FOLLOW_UP_CONSUMED,
                    "follow_up", "after the answer");
        }
    }

    @Test
    void steeringIsConsumedBeforeFollowUpAtTheCompletionBoundary() throws Exception {
        ControllableModel model = new ControllableModel();

        try (AgentRunner runner = AgentRunners.create()) {
            AgentRunHandle handle = runner.start(definition(model), request("initial"));
            EventProbe events = new EventProbe();
            handle.events().subscribe(events);
            model.awaitFirstCall();

            assertThat(handle.followUp(user("follow_up", "later")).toCompletableFuture().join().accepted()).isTrue();
            AgentMessage resolvedSteering = AgentMessage
                .builder(MessageId.of("steer"), MessageRole.USER)
                .text("first\n<internal-context>hidden</internal-context>")
                .metadata(Map.of("compileflow.runtime.control.display-preview", "first"))
                .build();
            assertThat(handle.steer(resolvedSteering).toCompletableFuture().join().accepted()).isTrue();
            model.completeFirst("candidate");
            AgentResult result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
            events.await(Duration.ofSeconds(1));

            assertThat(result.text()).isEqualTo("answer-3");
            assertThat(model.requests()).hasSize(3);
            assertThat(texts(model.requests().get(1)))
                .contains("first\n<internal-context>hidden</internal-context>")
                .doesNotContain("later");
            assertThat(texts(model.requests().get(2)))
                .containsSubsequence("first\n<internal-context>hidden</internal-context>", "answer-2", "later");
            assertThat(events.codes())
                .containsSubsequence(AgentEventCodes.FOLLOW_UP_ACCEPTED, AgentEventCodes.STEERING_ACCEPTED,
                        AgentEventCodes.STEERING_CONSUMED, AgentEventCodes.FOLLOW_UP_CONSUMED);
            assertControlIdentity(events, AgentEventCodes.STEERING_ACCEPTED, AgentEventCodes.STEERING_CONSUMED, "steer",
                    "first");
            assertControlIdentity(events, AgentEventCodes.FOLLOW_UP_ACCEPTED, AgentEventCodes.FOLLOW_UP_CONSUMED,
                    "follow_up", "later");
        }
    }

    @Test
    void steeringAndCompletionRaceNeverAcceptsStrandedInput() throws Exception {
        ExecutorService racers = Executors.newFixedThreadPool(2);
        try (AgentRunner runner = AgentRunners.create()) {
            for (int iteration = 0; iteration < 200; iteration++) {
                ControllableModel model = new ControllableModel();
                AgentRunHandle handle = runner.start(definition(model), request("initial"));
                model.awaitFirstCall();
                CountDownLatch start = new CountDownLatch(1);
                AgentMessage steering = user("steer_" + iteration, "priority-" + iteration);

                var control = racers.submit(() -> {
                    await(start);
                    return handle.steer(steering).toCompletableFuture().join();
                });
                var completion = racers.submit(() -> {
                    await(start);
                    return model.completeFirst("candidate");
                });

                start.countDown();
                ControlResult decision = control.get(1, TimeUnit.SECONDS);
                completion.get(1, TimeUnit.SECONDS);
                AgentResult result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);

                if (decision.accepted()) {
                    assertThat(result.text()).as("accepted iteration %s", iteration).isEqualTo("answer-2");
                    assertThat(model.requests()).hasSize(2);
                    assertThat(texts(model.requests().get(1))).contains(steering.requireTextOnly());
                } else {
                    assertThat(result.text()).as("rejected iteration %s", iteration).isEqualTo("candidate");
                    assertThat(model.requests()).hasSize(1);
                }
            }
        } finally {
            racers.shutdownNow();
        }
    }

    @Test
    void abortAndSteeringRaceHasOnlyOrderedOutcomes() throws Exception {
        ExecutorService racers = Executors.newFixedThreadPool(2);
        try (AgentRunner runner = AgentRunners.create()) {
            for (int iteration = 0; iteration < 200; iteration++) {
                int currentIteration = iteration;
                ControllableModel model = new ControllableModel();
                AgentRunHandle handle = runner.start(definition(model), request("initial"));
                EventProbe events = new EventProbe();
                handle.events().subscribe(events);
                model.awaitFirstCall();
                CountDownLatch start = new CountDownLatch(1);

                var steering = racers.submit(() -> {
                    await(start);
                    return handle
                        .steer(user("steer_" + currentIteration, "priority-" + currentIteration))
                        .toCompletableFuture()
                        .join();
                });
                var cancellation = racers.submit(() -> {
                    await(start);
                    return handle.cancel("cancel-" + currentIteration).toCompletableFuture().join();
                });

                start.countDown();
                ControlResult steeringDecision = steering.get(1, TimeUnit.SECONDS);
                ControlResult cancellationDecision = cancellation.get(1, TimeUnit.SECONDS);
                AgentResult result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);
                events.await(Duration.ofSeconds(1));

                assertThat(cancellationDecision.accepted()).isTrue();
                assertThat(result.termination()).as("iteration %s", iteration).isEqualTo(
                        RunTermination.MODEL_OUTCOME_UNKNOWN);
                if (steeringDecision.accepted()) {
                    assertThat(events.codes())
                        .containsSubsequence(AgentEventCodes.STEERING_ACCEPTED, AgentEventCodes.CANCEL_ACCEPTED,
                                AgentEventCodes.MODEL_OUTCOME_UNKNOWN, AgentEventCodes.RUN_FAILED);
                } else {
                    assertThat(events.codes()).doesNotContain(AgentEventCodes.STEERING_ACCEPTED);
                }
            }
        } finally {
            racers.shutdownNow();
        }
    }

    @Test
    void finalCommitClosesAbortGateBeforePersistenceStarts() throws Exception {
        ControllableModel model = new ControllableModel();
        CountDownLatch commitStarted = new CountDownLatch(1);
        CountDownLatch releaseCommit = new CountDownLatch(1);
        CausalCommitter committer = new CausalCommitter() {
            @Override
            public void commitFinal(AgentMessage message) {
                commitStarted.countDown();
                try {
                    if (!releaseCommit.await(1, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release final commit");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while committing final result", interrupted);
                }
            }
        };

        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            AgentRunHandle handle = runner.start(definition(model), request("initial"), (runId, deadline, cancellation) -> committer, RunStepMaterializer.none(), ignored -> RunControlInbox.inMemory());
            model.awaitFirstCall();
            model.completeFirst("candidate");
            assertThat(commitStarted.await(1, TimeUnit.SECONDS)).isTrue();

            ControlResult cancellation = handle.cancel("too late").toCompletableFuture().get(1, TimeUnit.SECONDS);
            releaseCommit.countDown();
            AgentResult result = handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS);

            assertThat(cancellation.accepted()).isFalse();
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("candidate");
        }
    }

    @Test
    void harnessInboxSeesClaimCommitConsumptionAndTerminalInOrder() throws Exception {
        ControllableModel model = new ControllableModel();
        RecordingInbox inbox = new RecordingInbox();

        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            AgentRunHandle handle = runner.start(definition(model), request("initial"), CausalCommitterFactory.none(), RunStepMaterializer.none(), ignored -> inbox);
            model.awaitFirstCall();

            assertThat(handle.followUp(user("follow_up", "after")).toCompletableFuture().join().accepted()).isTrue();
            model.completeFirst("candidate");
            assertThat(handle.result().toCompletableFuture().get(1, TimeUnit.SECONDS).termination())
                .isEqualTo(RunTermination.COMPLETED);

            assertThat(inbox.facts())
                .containsSubsequence("offer:FOLLOW_UP:follow_up", "claim:FOLLOW_UP:follow_up", "consumed:follow_up",
                        "terminal:COMPLETED");
        }
    }

    @Test
    void executorRejectionSettlesAnOpenedHarnessInbox() {
        RecordingInbox inbox = new RecordingInbox();
        AgentRunnerOptions options = AgentRunnerOptions
            .builder()
            .executor(command -> {
                throw new RejectedExecutionException("closed pool");
            })
            .build();

        try (AgentLoopRunner runner = new AgentLoopRunner(options)) {
            assertThatThrownBy(() -> runner.start(definition(new ControllableModel()), request("initial"), CausalCommitterFactory.none(), RunStepMaterializer.none(), ignored -> inbox))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessage("Agent runner executor rejected the run");
            assertThat(inbox.facts()).containsExactly("terminal:INTERNAL_FAILURE");
        }
    }

    private static Agent definition(AgentModel model) {
        return Agent
            .builder()
            .id("control-linearization")
            .version("1.0.0")
            .instructions("Test control boundaries")
            .model(model)
            .build();
    }

    private static AgentRequest request(String text) {
        return new AgentRequest(List.of(user("initial", text)), Map.of());
    }

    private static AgentMessage user(String id, String text) {
        return AgentMessage.user(MessageId.of(id), text);
    }

    private static List<String> texts(ModelRequest request) {
        return request.messages().stream().map(AgentMessage::requireTextOnly).toList();
    }

    private static void assertControlIdentity(EventProbe probe,
            EventCode acceptedCode,
            EventCode consumedCode, String messageId, String preview) {
        AgentEvent accepted =
                probe
            .events()
            .stream()
            .filter(event -> event.code().equals(acceptedCode))
            .findFirst()
            .orElseThrow();
        AgentEvent consumed =
                probe
            .events()
            .stream()
            .filter(event -> event.code().equals(consumedCode))
            .findFirst()
            .orElseThrow();
        assertThat(accepted.sequence()).isLessThan(consumed.sequence());
        assertThat(accepted.attributes())
            .containsEntry("messageId", messageId)
            .containsEntry("preview", preview)
            .containsEntry("truncated", "false");
        assertThat(consumed.attributes()).isEqualTo(accepted.attributes());
    }

    private static void await(CountDownLatch latch) throws Exception {
        if (!latch.await(1, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting for race start");
        }
    }

    private static final class ControllableModel implements AgentModel {
        private final CountDownLatch firstCall = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> firstResponse = new CompletableFuture<>();
        private final List<ModelRequest> requests = Collections.synchronizedList(new ArrayList<>());

        @Override
        public String id() {
            return "control-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            int requestNumber;
            synchronized (requests) {
                requests.add(request);
                requestNumber = requests.size();
            }
            if (requestNumber == 1) {
                firstCall.countDown();
                return firstResponse;
            }
            return CompletableFuture.completedFuture(response("model_" + requestNumber, "answer-" + requestNumber));
        }

        void awaitFirstCall() throws Exception {
            if (!firstCall.await(1, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for first model call");
            }
        }

        boolean completeFirst(String text) {
            return firstResponse.complete(response("model_1", text));
        }

        List<ModelRequest> requests() {
            synchronized (requests) {
                return List.copyOf(requests);
            }
        }

        private static ModelResponse response(String id, String text) {
            return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), text, List.of()));
        }
    }

    private static final class RecordingInbox implements RunControlInbox {
        private final RunControlInbox delegate = RunControlInbox.inMemory();
        private final List<String> facts = new ArrayList<>();

        @Override
        public synchronized void offer(Placement placement, AgentMessage message) {
            delegate.offer(placement, message);
            facts.add("offer:" + placement + ':' + message.id().value());
        }

        @Override
        public synchronized List<AgentMessage> claim(Placement placement) {
            List<AgentMessage> messages = delegate.claim(placement);
            for (AgentMessage message : messages) {
                facts.add("claim:" + placement + ':' + message.id().value());
            }
            return messages;
        }

        @Override
        public synchronized void markConsumed(List<AgentMessage> messages) {
            for (AgentMessage message : messages) {
                facts.add("consumed:" + message.id().value());
            }
        }

        @Override
        public synchronized void settleRun(RunTermination termination) {
            delegate.settleRun(termination);
            facts.add("terminal:" + termination);
        }

        synchronized List<String> facts() {
            return List.copyOf(facts);
        }
    }
}
