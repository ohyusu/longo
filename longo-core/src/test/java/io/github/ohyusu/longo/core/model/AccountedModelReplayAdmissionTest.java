package io.github.ohyusu.longo.core.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Original accepted outcomes are reads; cost contracts admit only new attempts. */
class AccountedModelReplayAdmissionTest {
    private static final Clock CLOCK = Clock.systemUTC();
    private static final ModelAttemptPolicy POLICY = new ModelAttemptPolicy("replay-admission",
            ModelAttemptPolicy.CostMode.STRICT, false, Duration.ofSeconds(5), 1, Set.of());
    private static final ModelRequest REQUEST = new ModelRequest(
            List.of(AgentMessage.user(MessageId.of("question"), "original request")), List.of(), Map.of());

    @Test
    void acceptedResponseDoesNotReadUnavailableOrUntrustedCurrentCost() {
        var store = new InMemoryModelAttemptStore(CLOCK);
        var dispatches = new AtomicInteger();
        AgentModel provider = model(ignored -> {
            dispatches.incrementAndGet();
            return CompletableFuture.completedFuture(response());
        });
        var context = context("accepted");
        var original = accounted(provider, store, ignored -> cost(true))
                .generate(REQUEST, context, ignored -> {}).toCompletableFuture().join();
        var facts = store.observeCall(context.runId().value(), context.turnId().value());
        var usage = store.usage(context.runId().value());

        for (boolean throwsWhenRead : List.of(true, false)) {
            var estimates = new AtomicInteger();
            var recovered = accounted(provider, store, ignored -> {
                estimates.incrementAndGet();
                if (throwsWhenRead) throw new IllegalStateException("Current price contract is unavailable");
                return cost(false);
            });
            assertThat(recovered.generate(REQUEST, context, ignored -> {}).toCompletableFuture().join())
                    .isEqualTo(original);
            assertThat(estimates).hasValue(0);
            assertThat(dispatches).hasValue(1);
            assertThat(store.observeCall(context.runId().value(), context.turnId().value())).isEqualTo(facts);
            assertThat(store.usage(context.runId().value())).isEqualTo(usage);
        }
    }

    @Test
    void acceptedTerminalFailureRetainsOriginalCodeUsageAndReceiptWithoutRepricing() {
        var store = new InMemoryModelAttemptStore(CLOCK);
        var dispatches = new AtomicInteger();
        var estimates = new AtomicInteger();
        var reported = new ModelUsage(7, 3, new BigDecimal("0.15"));
        AgentModel provider = model(ignored -> {
            dispatches.incrementAndGet();
            return CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "original-rejection", "Original terminal rejection", null, Optional.of("original-receipt"),
                    Optional.empty(), reported));
        });
        var context = context("failed");
        var original = accounted(provider, store, ignored -> cost(true));
        assertThatThrownBy(() -> original.generate(REQUEST, context, ignored -> {}).toCompletableFuture().join())
                .hasCauseInstanceOf(ModelExecutionException.class);
        var facts = store.observeCall(context.runId().value(), context.turnId().value());
        var recovered = accounted(provider, store, ignored -> {
            estimates.incrementAndGet();
            throw new IllegalStateException("Current price contract is unavailable");
        });
        assertThatThrownBy(() -> recovered.generate(REQUEST, context, ignored -> {}).toCompletableFuture().join())
                .cause().isInstanceOfSatisfying(ModelExecutionException.class, failure -> {
                    assertThat(failure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                    assertThat(failure.errorCode()).isEqualTo("original-rejection");
                    assertThat(failure.providerResponseId()).contains("original-receipt");
                    assertThat(failure.usage()).isEqualTo(reported);
                });
        assertThat(estimates).hasValue(0);
        assertThat(dispatches).hasValue(1);
        assertThat(store.observeCall(context.runId().value(), context.turnId().value())).isEqualTo(facts);
    }

    @Test
    void absentAndOpenCallsStillRejectUntrustedCostWithoutNewDispatch() {
        var store = new InMemoryModelAttemptStore(CLOCK);
        var dispatches = new AtomicInteger();
        var pending = new CompletableFuture<ModelResponse>();
        AgentModel provider = model(ignored -> {
            dispatches.incrementAndGet();
            return pending;
        });
        var unavailable = accounted(provider, store, ignored -> cost(false));
        var absent = context("absent");
        assertCostRejected(unavailable, absent);
        assertThat(store.observeCall(absent.runId().value(), absent.turnId().value())).isEmpty();
        assertThat(dispatches).hasValue(0);

        var open = context("open");
        var original = accounted(provider, store, ignored -> cost(true))
                .generate(REQUEST, open, ignored -> {}).toCompletableFuture();
        var facts = store.observeCall(open.runId().value(), open.turnId().value());
        assertThat(facts).hasSize(1);
        assertThat(facts.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.OPEN);
        assertCostRejected(unavailable, open);
        assertThat(store.observeCall(open.runId().value(), open.turnId().value())).isEqualTo(facts);
        assertThat(dispatches).hasValue(1);
        pending.complete(response());
        assertThat(original.join().message().requireTextOnly()).isEqualTo("Original answer");
    }

    @Test
    void conflictingOriginalRequestStillRejectsBeforeRepricingOrDispatch() {
        var store = new InMemoryModelAttemptStore(CLOCK);
        var dispatches = new AtomicInteger();
        var estimates = new AtomicInteger();
        AgentModel provider = model(ignored -> {
            dispatches.incrementAndGet();
            return CompletableFuture.completedFuture(response());
        });
        var context = context("conflict");
        accounted(provider, store, ignored -> cost(true))
                .generate(REQUEST, context, ignored -> {}).toCompletableFuture().join();
        var facts = store.observeCall(context.runId().value(), context.turnId().value());
        var recovered = accounted(provider, store, ignored -> {
            estimates.incrementAndGet();
            throw new IllegalStateException("Current price contract is unavailable");
        });
        var changed = new ModelRequest(
                List.of(AgentMessage.user(MessageId.of("question"), "changed request")), List.of(), Map.of());
        assertThatThrownBy(() -> recovered.generate(changed, context, ignored -> {}).toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("Accepted outcome binding conflict");
        assertThat(estimates).hasValue(0);
        assertThat(dispatches).hasValue(1);
        assertThat(store.observeCall(context.runId().value(), context.turnId().value())).isEqualTo(facts);
    }

    private static void assertCostRejected(AccountedAgentModel model, ModelCallContext context) {
        assertThatThrownBy(() -> model.generate(REQUEST, context, ignored -> {}).toCompletableFuture().join())
                .cause().isInstanceOfSatisfying(ModelExecutionException.class,
                        failure -> assertThat(failure.errorCode()).isEqualTo("MODEL_COST_BOUND_UNAVAILABLE"));
    }

    private static AccountedAgentModel accounted(AgentModel provider, ModelAttemptStore store,
            Function<ModelRequest, ModelAttemptCost> cost) {
        return new AccountedAgentModel(provider, store, POLICY, cost, CLOCK);
    }

    private static ModelAttemptCost cost(boolean trusted) {
        return new ModelAttemptCost(new BigDecimal("0.4"), trusted);
    }

    private static ModelCallContext context(String call) {
        return new ModelCallContext(RunId.of("replay-run-" + call), TurnId.of(call), Instant.now().plusSeconds(30),
                () -> false, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
    }

    private static ModelResponse response() {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("answer"), "Original answer", List.of()),
                Optional.of("original-receipt"), ModelResponseStatus.COMPLETE, "stop",
                new ModelUsage(2, 1, new BigDecimal("0.2")), Map.of());
    }

    private static AgentModel model(Function<ModelCallContext, CompletionStage<ModelResponse>> generate) {
        return new AgentModel() {
            public String id() { return "replay-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) { return generate.apply(context); }
        };
    }
}
