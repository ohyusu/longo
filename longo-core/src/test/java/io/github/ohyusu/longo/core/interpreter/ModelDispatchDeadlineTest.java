package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ModelDispatchDeadlineTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration LIMIT = Duration.ofSeconds(1);

    @Test
    void deadlineBeforeModelInvocationStartsProvesNoModelOutcome() throws Exception {
        verifyTimeout(true, RunTermination.LIMIT_REACHED, "budget.duration");
    }

    @Test
    void deadlineAfterUnreportedModelInvocationStartsRetainsUnknownOutcome() throws Exception {
        verifyTimeout(false, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.timeout-outcome-unknown");
    }

    private static void verifyTimeout(boolean queueModelInvocation, RunTermination termination, String reason)
            throws Exception {
        DeadlineClock clock = new DeadlineClock();
        BoundaryExecutor boundaries = new BoundaryExecutor(clock, queueModelInvocation);
        AtomicInteger materializations = new AtomicInteger();
        AtomicInteger modelCalls = new AtomicInteger();
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "deadline-dispatch";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                modelCalls.incrementAndGet();
                // The adapter intentionally leaves physical-attempt evidence UNREPORTED.
                clock.expire();
                return new CompletableFuture<>();
            }
        };
        RunStepMaterializer materializer = (agent, request, runId, turnId, turn, conversation, usage, deadline,
                cancellation) -> {
            materializations.incrementAndGet();
            return RunStepMaterializer.none().materialize(agent, request, runId, turnId, turn, conversation, usage,
                    deadline, cancellation);
        };
        Agent agent = Agent.builder().id("deadline-dispatch").instructions("Answer").model(model).build();
        AgentRequest request = AgentRequest.text("go").withLimits(RunLimits.builder().maxDuration(LIMIT).build());
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).build(),
                CausalCommitterFactory.none(), boundaries)) {
            AgentResult result = runner.start(agent, request, CausalCommitterFactory.none(), materializer)
                .result().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertThat(materializations).hasValue(1);
            assertThat(boundaries.submissions).hasValue(2);
            assertThat(modelCalls).hasValue(queueModelInvocation ? 0 : 1);
            if (queueModelInvocation) {
                // BoundaryAwaiter has cancelled the owned task before classifying timeout.
                // Running that queued task after the deadline must not enter the model.
                assertThat(boundaries.queued.get()).isNotNull();
                boundaries.queued.get().run();
                assertThat(modelCalls).hasValue(0);
            }
            assertThat(result.termination()).isEqualTo(termination);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo(reason);
        }
    }

    /**
     * Executes step materialization immediately. For the no-dispatch case it
     * captures the second boundary and expires the clock before returning from
     * execute, so no elapsed sleep or scheduling race establishes the timeout.
     */
    private static final class BoundaryExecutor extends AbstractExecutorService {
        private final DeadlineClock clock;
        private final boolean queueModelInvocation;
        private final AtomicInteger submissions = new AtomicInteger();
        private final AtomicReference<Runnable> queued = new AtomicReference<>();
        private volatile boolean shutdown;

        private BoundaryExecutor(DeadlineClock clock, boolean queueModelInvocation) {
            this.clock = clock;
            this.queueModelInvocation = queueModelInvocation;
        }

        @Override
        public void execute(Runnable command) {
            if (shutdown) {
                throw new RejectedExecutionException("executor is closed");
            }
            int submission = submissions.incrementAndGet();
            if (queueModelInvocation && submission == 2) {
                queued.set(command);
                clock.expire();
            } else {
                command.run();
            }
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }
    }

    private static final class DeadlineClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(START);

        private void expire() {
            now.set(START.plus(LIMIT));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now.get(), zone);
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
