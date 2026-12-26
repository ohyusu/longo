package io.github.ohyusu.longo.core.interpreter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.core.model.InMemoryModelAttemptStore;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class RunQueuedModelBudgetTest {
    @Test
    void queuedProviderCannotDispatchAfterPriorPhysicalInputUsageExceedsRunLimit() throws Exception {
        assertLatePhysicalUsageStopsDispatch(new ModelUsage(9, 0, new BigDecimal("0.1")),
                "budget.input-tokens");
    }

    @Test
    void queuedProviderCannotDispatchAfterPriorPhysicalOutputUsageExceedsRunLimit() throws Exception {
        assertLatePhysicalUsageStopsDispatch(new ModelUsage(0, 10, new BigDecimal("0.1")),
                "budget.output-tokens");
    }

    private void assertLatePhysicalUsageStopsDispatch(ModelUsage late, String reason) throws Exception {
        var queued = new ArrayList<Runnable>();
        var entries = new AtomicInteger();
        var limits = RunLimits.builder().maxInputTokens(10).maxOutputTokens(10).maxCost(BigDecimal.TEN).build();
        var scope = new RunModelCallScope(RunId.of("queued-budget"), limits, Instant.now().plusSeconds(30),
                Clock.systemUTC(), new BoundaryInvoker(queued::add), () -> false);
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var model = new AccountedAgentModel(new AgentModel() {
            public String id() { return "queued-budget-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                entries.incrementAndGet();
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(MessageId.of("answer"), "answer", List.of()), Optional.of("answer"),
                        ModelResponseStatus.COMPLETE, "stop", new ModelUsage(2, 1, new BigDecimal("0.2")), Map.of()));
            }
        }, store, new ModelAttemptPolicy("queued-budget", ModelAttemptPolicy.CostMode.STRICT,
                false, Duration.ofSeconds(5), 1, Set.of()),
                ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), Clock.systemUTC());

        var first = scope.submit(TurnId.of("first"), model, request("first"), Optional.empty(),
                RunStepAuthority.UNRESTRICTED, ignored -> {});
        queued.remove(0).run();
        var accepted = first.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(entries).hasValue(1);
        var attempt = model.physicalAttempts(request("first"), first.context()).get(0).attempt().reservation().identity();

        var permit = new RunStepAuthority() {
            public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext context) {
                throw new AssertionError("Exhausted usage must be rejected before consuming the source permit");
            }
            public AdmissionDecision observeProvider(ModelResponse response) { throw new AssertionError(); }
        };
        var next = scope.submit(TurnId.of("next"), model, request("next"), Optional.empty(), permit, ignored -> {});
        assertThat(queued).hasSize(1);
        assertThat(next.possiblyStarted()).isFalse();
        // A distinct observation of the original physical attempt arrives only
        // after logical admission. Cost remains below the attested reservation
        // and Run limit, so the attempt store cannot replace the Run token gate.
        store.recordUsage(attempt, "late-charge", late);
        assertThat(store.usage(scope.runId().value()).decisionCost()).isLessThan(limits.maxCost());

        queued.remove(0).run();

        assertThat(entries).as("No new physical Provider entry after already-known usage exceeded the Run limit")
                .hasValue(1);
        assertThat(next.possiblyStarted()).isFalse();
        assertThat(model.physicalAttempts(request("next"), next.context())).isEmpty();
        assertThatThrownBy(() -> next.result().toCompletableFuture().get(5, TimeUnit.SECONDS))
                .cause().isInstanceOfSatisfying(AgentLoopState.Failure.class,
                        failure -> assertThat(failure.reasonCode()).isEqualTo(reason));
        assertThat(next.usage()).isEqualTo(ModelUsage.zero());
        assertThat(scope.refreshUsage().usage()).isEqualTo(accepted.usage().plus(late));
        assertThat(first.result().toCompletableFuture().join()).isSameAs(accepted);
        assertThat(scope.submit(TurnId.of("next"), model, request("next"), Optional.empty(),
                RunStepAuthority.UNRESTRICTED, ignored -> {})).isSameAs(next);
        assertThat(entries).hasValue(1);
    }

    private static ModelRequest request(String text) {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), text)), List.of(), Map.of());
    }
}
